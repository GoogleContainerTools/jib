/*
 * Copyright 2018 Google LLC.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */

package com.google.cloud.tools.jib.cache;

import com.google.cloud.tools.jib.api.DescriptorDigest;
import com.google.cloud.tools.jib.api.ImageReference;
import com.google.cloud.tools.jib.api.LayerCompression;
import com.google.cloud.tools.jib.blob.Blob;
import com.google.cloud.tools.jib.blob.BlobDescriptor;
import com.google.cloud.tools.jib.blob.Blobs;
import com.google.cloud.tools.jib.cache.Retry.Action;
import com.google.cloud.tools.jib.filesystem.LockFile;
import com.google.cloud.tools.jib.filesystem.TempDirectoryProvider;
import com.google.cloud.tools.jib.hash.CountingDigestOutputStream;
import com.google.cloud.tools.jib.hash.Digests;
import com.google.cloud.tools.jib.image.LayerMediaTypes;
import com.google.cloud.tools.jib.image.json.BuildableManifestTemplate;
import com.google.cloud.tools.jib.image.json.ContainerConfigurationTemplate;
import com.google.cloud.tools.jib.image.json.ImageMetadataTemplate;
import com.google.cloud.tools.jib.image.json.ManifestAndConfigTemplate;
import com.google.cloud.tools.jib.image.json.ManifestTemplate;
import com.google.cloud.tools.jib.image.json.V21ManifestTemplate;
import com.google.cloud.tools.jib.json.JsonTemplate;
import com.google.cloud.tools.jib.json.JsonTemplateMapper;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import javax.annotation.Nullable;
import org.apache.commons.compress.compressors.CompressorException;

/** Writes to the default cache storage engine. */
class CacheStorageWriter {

  /** Holds information about a layer that was written. */
  private static class WrittenLayer {

    private final DescriptorDigest layerDigest;
    private final DescriptorDigest layerDiffId;
    private final long layerSize;

    private WrittenLayer(
        DescriptorDigest layerDigest, DescriptorDigest layerDiffId, long layerSize) {
      this.layerDigest = layerDigest;
      this.layerDiffId = layerDiffId;
      this.layerSize = layerSize;
    }
  }

  private static void verifyImageMetadata(ImageMetadataTemplate metadata) {
    Predicate<ManifestAndConfigTemplate> isManifestNull = pair -> pair.getManifest() == null;
    Predicate<ManifestAndConfigTemplate> isConfigNull = pair -> pair.getConfig() == null;
    Predicate<ManifestAndConfigTemplate> isDigestNull = pair -> pair.getManifestDigest() == null;

    List<ManifestAndConfigTemplate> manifestsAndConfigs = metadata.getManifestsAndConfigs();
    Preconditions.checkArgument(!manifestsAndConfigs.isEmpty(), "no manifests given");
    Preconditions.checkArgument(
        manifestsAndConfigs.stream().noneMatch(isManifestNull), "null manifest(s)");
    Preconditions.checkArgument(
        metadata.getManifestList() != null || manifestsAndConfigs.size() == 1,
        "manifest list missing while multiple manifests given");

    ManifestTemplate firstManifest = manifestsAndConfigs.get(0).getManifest();
    if (firstManifest instanceof V21ManifestTemplate) {
      Preconditions.checkArgument(
          metadata.getManifestList() == null, "manifest list given for schema 1");
      Preconditions.checkArgument(
          isConfigNull.test(manifestsAndConfigs.get(0)), "container config given for schema 1");
    } else if (firstManifest instanceof BuildableManifestTemplate) {
      Preconditions.checkArgument(
          manifestsAndConfigs.stream().noneMatch(isConfigNull), "null container config(s)");
      if (metadata.getManifestList() != null) {
        Preconditions.checkArgument(
            manifestsAndConfigs.stream().noneMatch(isDigestNull), "null manifest digest(s)");
      }
    } else {
      throw new IllegalArgumentException("Unknown manifest type: " + firstManifest);
    }
  }

  /**
   * Attempts to move {@code source} to {@code destination}. If {@code destination} already exists,
   * this does nothing. Attempts an atomic move first, and falls back to non-atomic if the
   * filesystem does not support atomic moves.
   *
   * @param source the source path
   * @param destination the destination path
   * @throws IOException if an I/O exception occurs
   */
  @VisibleForTesting
  static void moveIfDoesNotExist(Path source, Path destination) throws IOException {
    String errorMessage =
        String.format(
            "unable to move: %s to %s; such failures are often caused by interference from "
                + "antivirus (https://github.com/GoogleContainerTools/jib/issues/3127#issuecomment-796838294), "
                + "or rarely if the operation is not supported by the file system (for example: "
                + "special non-local file system)",
            source, destination);

    try {
      Action<IOException> rename =
          () -> {
            if (Files.exists(destination)) {
              // If the file already exists, we skip renaming and use the existing file.
              // This happens, e.g., if a new layer happens to have the same content as a
              // previously-cached layer or the same layer is being cached concurrently.
              return true;
            }
            Files.move(source, destination);
            return Files.exists(destination);
          };
      // Some Windows users report java.nio.file.AccessDeniedException that we suspect is caused
      // by anti-virus programs, like Windows Defender, that open new files for scanning.
      // Retry the rename up to 10 times, with 15ms pause between each retry.
      if (!Retry.action(rename)
          .maximumRetries(10)
          .retryOnException(ex -> ex instanceof FileSystemException)
          .sleep(15, TimeUnit.MILLISECONDS)
          .run()) {
        throw new IOException(errorMessage);
      }

    } catch (IOException ex) {
      throw new IOException(errorMessage, ex);
    }
  }

  /**
   * Writes a json template to the destination path by writing to a temporary file then moving the
   * file.
   *
   * @param jsonTemplate the json template
   * @param destination the destination path
   * @throws IOException if an I/O exception occurs
   */
  private static void writeJsonTemplate(JsonTemplate jsonTemplate, Path destination)
      throws IOException {
    Path temporaryFile = Files.createTempFile(destination.getParent(), null, null);
    temporaryFile.toFile().deleteOnExit();
    try (OutputStream outputStream = Files.newOutputStream(temporaryFile)) {
      JsonTemplateMapper.writeTo(jsonTemplate, outputStream);
    }

    // Attempts an atomic move first, and falls back to non-atomic if the file system does not
    // support atomic moves.
    try {
      Files.move(
          temporaryFile,
          destination,
          StandardCopyOption.ATOMIC_MOVE,
          StandardCopyOption.REPLACE_EXISTING);

    } catch (AtomicMoveNotSupportedException ignored) {
      Files.move(temporaryFile, destination, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private final CacheStorageFiles cacheStorageFiles;

  private final BooleanSupplier zstdAvailable;

  CacheStorageWriter(CacheStorageFiles cacheStorageFiles) {
    this(cacheStorageFiles, LayerCompressions::isZstdAvailable);
  }

  @VisibleForTesting
  CacheStorageWriter(CacheStorageFiles cacheStorageFiles, BooleanSupplier zstdAvailable) {
    this.cacheStorageFiles = cacheStorageFiles;
    this.zstdAvailable = zstdAvailable;
  }

  /**
   * Writes a compressed layer {@link Blob}.
   *
   * <p>The {@code compressedLayerBlob} is written to the layer directory under the layers directory
   * corresponding to the layer blob.
   *
   * @param compressedLayerBlob the compressed layer {@link Blob} to write out
   * @param mediaType the media type of the layer in the image manifest
   * @param configDiffId the diff ID of the layer in the image configuration, used when the layer
   *     cannot be decompressed; {@code null} if unknown
   * @return the {@link CachedLayer} representing the written entry
   * @throws IOException if an I/O exception occurs
   */
  CachedLayer writeCompressed(
      Blob compressedLayerBlob, String mediaType, @Nullable DescriptorDigest configDiffId)
      throws IOException {
    // Creates the layers directory if it doesn't exist.
    Files.createDirectories(cacheStorageFiles.getLayersDirectory());

    // Creates the temporary directory.
    Files.createDirectories(cacheStorageFiles.getTemporaryDirectory());
    try (TempDirectoryProvider tempDirectoryProvider = new TempDirectoryProvider()) {
      Path temporaryLayerDirectory =
          tempDirectoryProvider.newDirectory(cacheStorageFiles.getTemporaryDirectory());

      // Writes the layer file to the temporary directory.
      WrittenLayer writtenLayer =
          writeCompressedLayerBlobToDirectory(
              compressedLayerBlob, temporaryLayerDirectory, configDiffId);

      // Moves the temporary directory to the final location.
      moveIfDoesNotExist(
          temporaryLayerDirectory, cacheStorageFiles.getLayerDirectory(writtenLayer.layerDigest));

      // Updates cachedLayer with the blob information.
      Path layerFile =
          cacheStorageFiles.getLayerFile(writtenLayer.layerDigest, writtenLayer.layerDiffId);
      return CachedLayer.builder()
          .setLayerDigest(writtenLayer.layerDigest)
          .setLayerDiffId(writtenLayer.layerDiffId)
          .setLayerSize(writtenLayer.layerSize)
          .setLayerBlob(Blobs.from(layerFile))
          .setLayerMediaType(mediaType)
          .build();
    }
  }

  /**
   * Writes an uncompressed {@link Blob} out to the cache directory.
   *
   * <p>Cache is written out in the form:
   *
   * <ul>
   *   <li>The {@code uncompressedLayerBlob} is compressed with {@code compression} and written to
   *       the layer directory under the layers directory corresponding to the layer blob.
   *   <li>The name of {@code compression} is written to the compression file in the layer
   *       directory.
   *   <li>The {@code selector} is written to the selector file under the selectors directory.
   * </ul>
   *
   * @param uncompressedLayerBlob the {@link Blob} containing the uncompressed layer contents to
   *     write out
   * @param compression the compression to write the layer with
   * @param selector the optional selector digest to also reference this layer data. A selector
   *     digest may be a secondary identifier for a layer that is distinct from the default layer
   *     digest.
   * @return the {@link CachedLayer} representing the written entry
   * @throws IOException if an I/O exception occurs
   */
  CachedLayer writeUncompressed(
      Blob uncompressedLayerBlob, LayerCompression compression, @Nullable DescriptorDigest selector)
      throws IOException {
    // Creates the layers directory if it doesn't exist.
    Files.createDirectories(cacheStorageFiles.getLayersDirectory());

    // Creates the temporary directory. The temporary directory must be in the same FileStore as the
    // final location for Files.move to work.
    Files.createDirectories(cacheStorageFiles.getTemporaryDirectory());
    try (TempDirectoryProvider tempDirectoryProvider = new TempDirectoryProvider()) {
      Path temporaryLayerDirectory =
          tempDirectoryProvider.newDirectory(cacheStorageFiles.getTemporaryDirectory());

      // Writes the layer file to the temporary directory.
      WrittenLayer writtenLayer =
          writeUncompressedLayerBlobToDirectory(
              uncompressedLayerBlob, temporaryLayerDirectory, compression);
      writeCompressionFile(temporaryLayerDirectory, compression);

      // Moves the temporary directory to the final location.
      moveOrReplaceInvalid(
          temporaryLayerDirectory,
          cacheStorageFiles.getLayerDirectory(writtenLayer.layerDigest),
          compression::equals,
          tempDirectoryProvider);

      // Updates cachedLayer with the blob information.
      Path layerFile =
          cacheStorageFiles.getLayerFile(writtenLayer.layerDigest, writtenLayer.layerDiffId);
      CachedLayer.Builder cachedLayerBuilder =
          CachedLayer.builder()
              .setLayerDigest(writtenLayer.layerDigest)
              .setLayerDiffId(writtenLayer.layerDiffId)
              .setLayerSize(writtenLayer.layerSize)
              .setLayerBlob(Blobs.from(layerFile))
              .setLayerMediaType(LayerMediaTypes.forCompression(compression));

      // Write the selector file.
      if (selector != null) {
        writeSelector(selector, writtenLayer.layerDigest);
      }

      return cachedLayerBuilder.build();
    }
  }

  /**
   * Saves a local base image layer. A layer already saved with a recorded compression is kept and
   * returned as stored, whatever its compression.
   *
   * @param diffId the layer blob's diff ID
   * @param blob the blob to save, already in {@code compression}
   * @param compression the compression of {@code blob}
   * @return the {@link CachedLayer} representing the entry in the cache
   * @throws CacheCorruptedException if the layer already saved was found to be corrupted
   * @throws IOException if an I/O exception occurs
   */
  CachedLayer writeTarLayer(DescriptorDigest diffId, Blob blob, LayerCompression compression)
      throws IOException, CacheCorruptedException {
    Files.createDirectories(cacheStorageFiles.getLocalDirectory());
    Files.createDirectories(cacheStorageFiles.getTemporaryDirectory());
    try (TempDirectoryProvider tempDirectoryProvider = new TempDirectoryProvider()) {
      Path temporaryLayerDirectory =
          tempDirectoryProvider.newDirectory(cacheStorageFiles.getTemporaryDirectory());
      Path temporaryLayerFile = cacheStorageFiles.getTemporaryLayerFile(temporaryLayerDirectory);

      BlobDescriptor layerBlobDescriptor;
      try (OutputStream fileOutputStream =
          new BufferedOutputStream(Files.newOutputStream(temporaryLayerFile))) {
        layerBlobDescriptor = blob.writeTo(fileOutputStream);
      }

      // Renames the temporary layer file to its digest
      // (temp/temp -> temp/<digest>)
      String fileName = layerBlobDescriptor.getDigest().getHash();
      Path digestLayerFile = temporaryLayerDirectory.resolve(fileName);
      moveIfDoesNotExist(temporaryLayerFile, digestLayerFile);
      writeCompressionFile(temporaryLayerDirectory, compression);

      // Moves the temporary directory to directory named with diff ID
      // (temp/<digest> -> <diffID>/<digest>)
      Path destination = cacheStorageFiles.getLocalDirectory().resolve(diffId.getHash());
      moveOrReplaceInvalid(
          temporaryLayerDirectory, destination, stored -> true, tempDirectoryProvider);

      if (!Files.exists(destination.resolve(fileName))) {
        return readStoredTarLayer(diffId, destination);
      }
      return CachedLayer.builder()
          .setLayerDigest(layerBlobDescriptor.getDigest())
          .setLayerDiffId(diffId)
          .setLayerSize(layerBlobDescriptor.getSize())
          .setLayerBlob(Blobs.from(destination.resolve(fileName)))
          .setLayerMediaType(LayerMediaTypes.forCompression(compression))
          .build();
    }
  }

  /**
   * Moves {@code temporaryLayerDirectory} to {@code destination}. A {@code destination} without a
   * recorded compression, or with one that {@code isValidCompression} rejects, is invalid and gets
   * replaced; any other is kept.
   *
   * @param temporaryLayerDirectory the directory holding the new layer
   * @param destination the directory of the layer in the cache
   * @param isValidCompression tells whether a recorded compression makes {@code destination} valid
   * @param tempDirectoryProvider provides the directory the invalid entry is moved to
   * @throws IOException if an I/O exception occurs
   */
  private void moveOrReplaceInvalid(
      Path temporaryLayerDirectory,
      Path destination,
      Predicate<LayerCompression> isValidCompression,
      TempDirectoryProvider tempDirectoryProvider)
      throws IOException {
    // Without the lock, a second writer could move away the valid directory the first installed.
    try (LockFile ignored = LockFile.lock(cacheStorageFiles.getCacheDirectory().resolve("lock"))) {
      if (Files.exists(destination)
          && !cacheStorageFiles
              .readCompression(destination)
              .filter(isValidCompression)
              .isPresent()) {
        Path discardedDirectory =
            tempDirectoryProvider.newDirectory(cacheStorageFiles.getTemporaryDirectory());
        Files.move(destination, discardedDirectory.resolve(destination.getFileName()));
      }
      moveIfDoesNotExist(temporaryLayerDirectory, destination);
    }
  }

  private void writeCompressionFile(Path layerDirectory, LayerCompression compression)
      throws IOException {
    Files.write(
        cacheStorageFiles.getCompressionFile(layerDirectory),
        compression.getName().getBytes(StandardCharsets.UTF_8));
  }

  /**
   * Reads the local base image layer stored in {@code layerDirectory}.
   *
   * @param diffId the diff ID of the layer
   * @param layerDirectory the directory of the layer
   * @return the stored layer
   * @throws CacheCorruptedException if the directory does not hold one layer file and its
   *     compression
   * @throws IOException if an I/O exception occurs
   */
  private CachedLayer readStoredTarLayer(DescriptorDigest diffId, Path layerDirectory)
      throws IOException, CacheCorruptedException {
    Path layerFile = cacheStorageFiles.getLocalLayerFile(diffId);
    Optional<LayerCompression> storedCompression =
        cacheStorageFiles.readCompression(layerDirectory);
    if (!storedCompression.isPresent()) {
      throw new CacheCorruptedException(
          cacheStorageFiles.getCacheDirectory(),
          "No layer compression recorded in directory: " + layerDirectory);
    }
    return CachedLayer.builder()
        .setLayerDigest(cacheStorageFiles.getDigestFromFilename(layerFile))
        .setLayerDiffId(diffId)
        .setLayerSize(Files.size(layerFile))
        .setLayerBlob(Blobs.from(layerFile))
        .setLayerMediaType(LayerMediaTypes.forCompression(storedCompression.get()))
        .build();
  }

  /**
   * Saves image metadata (a manifest list and a list of manifest/container configuration pairs) for
   * an image reference.
   *
   * @param imageReference the image reference to store the metadata for
   * @param metadata the image metadata
   */
  void writeMetadata(ImageReference imageReference, ImageMetadataTemplate metadata)
      throws IOException {
    verifyImageMetadata(metadata);
    Path imageDirectory = cacheStorageFiles.getImageDirectory(imageReference);
    Files.createDirectories(imageDirectory);

    try (LockFile ignored = LockFile.lock(imageDirectory.resolve("lock"))) {
      writeJsonTemplate(metadata, imageDirectory.resolve("manifests_configs.json"));
    }
  }

  /**
   * Writes a container configuration to {@code (cache directory)/local/config/(image id)}.
   *
   * @param imageId the ID of the image to store the container configuration for
   * @param containerConfiguration the container configuration
   * @throws IOException if an I/O exception occurs
   */
  void writeLocalConfig(
      DescriptorDigest imageId, ContainerConfigurationTemplate containerConfiguration)
      throws IOException {
    Path configDirectory = cacheStorageFiles.getLocalDirectory().resolve("config");
    Files.createDirectories(configDirectory);
    writeJsonTemplate(containerConfiguration, configDirectory.resolve(imageId.getHash()));
  }

  /**
   * Writes a compressed {@code layerBlob} to the {@code layerDirectory}.
   *
   * @param compressedLayerBlob the compressed layer {@link Blob}
   * @param layerDirectory the directory for the layer
   * @param configDiffId the diff ID of the layer in the image configuration; {@code null} if
   *     unknown
   * @return a {@link WrittenLayer} with the written layer information
   * @throws IOException if an I/O exception occurs
   */
  private WrittenLayer writeCompressedLayerBlobToDirectory(
      Blob compressedLayerBlob, Path layerDirectory, @Nullable DescriptorDigest configDiffId)
      throws IOException {
    // Writes the layer file to the temporary directory.
    Path temporaryLayerFile = cacheStorageFiles.getTemporaryLayerFile(layerDirectory);

    BlobDescriptor layerBlobDescriptor;
    try (OutputStream fileOutputStream =
        new BufferedOutputStream(Files.newOutputStream(temporaryLayerFile))) {
      layerBlobDescriptor = compressedLayerBlob.writeTo(fileOutputStream);
    }

    // The decoder comes from the content: images exist whose zstd layers are declared as gzip.
    Optional<LayerCompression> detected = LayerCompressions.detect(temporaryLayerFile);
    DescriptorDigest layerDiffId =
        getDiffId(temporaryLayerFile, layerBlobDescriptor.getDigest(), detected, configDiffId);

    // Renames the temporary layer file to the correct filename.
    Path layerFile = layerDirectory.resolve(cacheStorageFiles.getLayerFilename(layerDiffId));
    moveIfDoesNotExist(temporaryLayerFile, layerFile);

    return new WrittenLayer(
        layerBlobDescriptor.getDigest(), layerDiffId, layerBlobDescriptor.getSize());
  }

  /**
   * Gets the diff ID of a layer file by decompressing it, or from the image configuration when the
   * file cannot be decompressed.
   *
   * @param layerFile the file containing the layer as pulled
   * @param layerDigest the digest of {@code layerFile}
   * @param detected the compression detected from the content of {@code layerFile}
   * @param configDiffId the diff ID of the layer in the image configuration; {@code null} if
   *     unknown
   * @return the diff ID
   * @throws IOException if an I/O exception occurs, or the diff ID cannot be determined
   */
  private DescriptorDigest getDiffId(
      Path layerFile,
      DescriptorDigest layerDigest,
      Optional<LayerCompression> detected,
      @Nullable DescriptorDigest configDiffId)
      throws IOException {
    if (detected.isPresent()) {
      Optional<InputStream> decompressed =
          LayerCompressions.decompress(layerFile, detected.get(), zstdAvailable);
      if (decompressed.isPresent()) {
        try (InputStream in = decompressed.get()) {
          return Digests.computeDigest(in).getDigest();
        }
      }
    }
    if (configDiffId != null) {
      return configDiffId;
    }
    if (!detected.isPresent()) {
      throw new IOException(
          new CompressorException("No Compressor found for the stream signature."));
    }
    throw new IOException(
        "Cannot decompress the "
            + detected.get().getName()
            + "-compressed layer "
            + layerDigest
            + ": no decoder is available"
            + (LayerCompression.ZSTD.equals(detected.get())
                ? "; com.github.luben:zstd-jni is needed to decompress it"
                : ""));
  }

  /**
   * Writes an uncompressed {@code layerBlob} to the {@code layerDirectory}, compressed with {@code
   * compression}.
   *
   * @param uncompressedLayerBlob the uncompressed layer {@link Blob}
   * @param layerDirectory the directory for the layer
   * @param compression the compression to write the layer with
   * @return a {@link WrittenLayer} with the written layer information
   * @throws IOException if an I/O exception occurs
   */
  private WrittenLayer writeUncompressedLayerBlobToDirectory(
      Blob uncompressedLayerBlob, Path layerDirectory, LayerCompression compression)
      throws IOException {
    Path temporaryLayerFile = cacheStorageFiles.getTemporaryLayerFile(layerDirectory);

    try (CountingDigestOutputStream compressedDigestOutputStream =
        new CountingDigestOutputStream(
            new BufferedOutputStream(Files.newOutputStream(temporaryLayerFile)))) {
      // Writes the layer with the compression. The original bytes are captured as the layer's
      // diff ID and the bytes outputted from the compression are captured as the layer's
      // content descriptor.
      OutputStream compressorStream =
          LayerCompressions.compress(compression, compressedDigestOutputStream);
      DescriptorDigest layerDiffId = uncompressedLayerBlob.writeTo(compressorStream).getDigest();

      // The compressor stream must be closed in order to write out the remaining compressed data.
      compressorStream.close();
      BlobDescriptor blobDescriptor = compressedDigestOutputStream.computeDigest();
      DescriptorDigest layerDigest = blobDescriptor.getDigest();
      long layerSize = blobDescriptor.getSize();

      // Renames the temporary layer file to the correct filename.
      Path layerFile = layerDirectory.resolve(cacheStorageFiles.getLayerFilename(layerDiffId));
      moveIfDoesNotExist(temporaryLayerFile, layerFile);

      return new WrittenLayer(layerDigest, layerDiffId, layerSize);
    }
  }

  /**
   * Writes the {@code selector} to a file in the selectors directory, with contents {@code
   * layerDigest}.
   *
   * @param selector the selector
   * @param layerDigest the layer digest it selects
   * @throws IOException if an I/O exception occurs
   */
  private void writeSelector(DescriptorDigest selector, DescriptorDigest layerDigest)
      throws IOException {
    Path selectorFile = cacheStorageFiles.getSelectorFile(selector);

    // Creates the selectors directory if it doesn't exist.
    Files.createDirectories(selectorFile.getParent());

    // Writes the selector to a temporary file and then moves the file to the intended location.
    Path temporarySelectorFile = Files.createTempFile(null, null);
    temporarySelectorFile.toFile().deleteOnExit();
    try (OutputStream fileOut = Files.newOutputStream(temporarySelectorFile)) {
      fileOut.write(layerDigest.getHash().getBytes(StandardCharsets.UTF_8));
    }

    // Attempts an atomic move first, and falls back to non-atomic if the file system does not
    // support atomic moves.
    try {
      Files.move(
          temporarySelectorFile,
          selectorFile,
          StandardCopyOption.ATOMIC_MOVE,
          StandardCopyOption.REPLACE_EXISTING);

    } catch (AtomicMoveNotSupportedException ignored) {
      Files.move(temporarySelectorFile, selectorFile, StandardCopyOption.REPLACE_EXISTING);
    }
  }
}
