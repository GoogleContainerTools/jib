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
import com.google.common.base.Splitter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.DigestException;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Resolves the files used in the default cache storage engine. */
class CacheStorageFiles {

  private static final String LAYERS_DIRECTORY = "layers";
  private static final String LOCAL_DIRECTORY = "local";
  private static final String IMAGES_DIRECTORY = "images";
  private static final String SELECTORS_DIRECTORY = "selectors";
  private static final String TEMPORARY_DIRECTORY = "tmp";
  private static final String TEMPORARY_LAYER_FILE_NAME = ".tmp.layer";
  private static final String COMPRESSION_FILE_NAME = "compression";

  /**
   * Returns whether or not {@code file} is a layer contents file.
   *
   * @param file the file to check
   * @return {@code true} if {@code file} is a layer contents file; {@code false} otherwise
   */
  static boolean isLayerFile(Path file) {
    return file.getFileName().toString().length() == DescriptorDigest.HASH_LENGTH;
  }

  private final Path cacheDirectory;

  CacheStorageFiles(Path cacheDirectory) {
    this.cacheDirectory = cacheDirectory;
  }

  /**
   * Gets the diff ID portion of the layer filename.
   *
   * @param layerFile the layer file to parse for the diff ID
   * @return the diff ID portion of the layer file filename
   * @throws CacheCorruptedException if no valid diff ID could be parsed
   */
  DescriptorDigest getDigestFromFilename(Path layerFile) throws CacheCorruptedException {
    try {
      String hash = layerFile.getFileName().toString();
      return DescriptorDigest.fromHash(hash);

    } catch (DigestException | IndexOutOfBoundsException ex) {
      throw new CacheCorruptedException(
          cacheDirectory, "Layer file did not include valid hash: " + layerFile, ex);
    }
  }

  /**
   * Gets the cache directory.
   *
   * @return the cache directory
   */
  Path getCacheDirectory() {
    return cacheDirectory;
  }

  /**
   * Resolves the layer contents file.
   *
   * @param layerDigest the layer digest
   * @param layerDiffId the layer diff Id
   * @return the layer contents file
   */
  Path getLayerFile(DescriptorDigest layerDigest, DescriptorDigest layerDiffId) {
    return getLayerDirectory(layerDigest).resolve(getLayerFilename(layerDiffId));
  }

  /**
   * Gets the filename for the layer file. The filename is in the form {@code <layer diff
   * ID>.layer}.
   *
   * @param layerDiffId the layer's diff ID
   * @return the layer filename
   */
  String getLayerFilename(DescriptorDigest layerDiffId) {
    return layerDiffId.getHash();
  }

  /**
   * Resolves the file holding the name of the compression of the layer in {@code layerDirectory}.
   *
   * @param layerDirectory the directory of the layer
   * @return the compression file
   */
  Path getCompressionFile(Path layerDirectory) {
    return layerDirectory.resolve(COMPRESSION_FILE_NAME);
  }

  /**
   * Finds the layer file of the local base image layer with the given diff ID.
   *
   * @param diffId the diff ID of the layer
   * @return the layer file
   * @throws CacheCorruptedException if the layer directory does not hold exactly one layer file
   * @throws IOException if an I/O exception occurs
   */
  Path getLocalLayerFile(DescriptorDigest diffId) throws IOException, CacheCorruptedException {
    Path layerDirectory = getLocalDirectory().resolve(diffId.getHash());
    try (Stream<Path> files = Files.list(layerDirectory)) {
      List<Path> layerFiles =
          files.filter(CacheStorageFiles::isLayerFile).collect(Collectors.toList());
      if (layerFiles.size() != 1) {
        throw new CacheCorruptedException(
            cacheDirectory,
            "No or multiple layer files found for layer hash "
                + diffId.getHash()
                + " in directory: "
                + layerDirectory);
      }
      return layerFiles.get(0);
    }
  }

  /**
   * Reads the compression recorded for the layer in {@code layerDirectory}.
   *
   * @param layerDirectory the directory of the layer
   * @return the recorded compression, or {@link Optional#empty()} if the compression file is
   *     missing or blank
   * @throws IOException if an I/O exception occurs
   */
  Optional<LayerCompression> readCompression(Path layerDirectory) throws IOException {
    String name;
    try {
      name =
          new String(Files.readAllBytes(getCompressionFile(layerDirectory)), StandardCharsets.UTF_8)
              .trim();
    } catch (NoSuchFileException ex) {
      return Optional.empty();
    }
    return name.isEmpty() ? Optional.empty() : Optional.of(LayerCompression.of(name));
  }

  /**
   * Resolves a selector file.
   *
   * @param selector the selector digest
   * @return the selector file
   */
  Path getSelectorFile(DescriptorDigest selector) {
    return cacheDirectory.resolve(SELECTORS_DIRECTORY).resolve(selector.getHash());
  }

  /**
   * Resolves the {@link #LAYERS_DIRECTORY} in the {@link #cacheDirectory}.
   *
   * @return the directory containing all the layer directories
   */
  Path getLayersDirectory() {
    return cacheDirectory.resolve(LAYERS_DIRECTORY);
  }

  /**
   * Gets the directory for the layer with digest {@code layerDigest}.
   *
   * @param layerDigest the digest of the layer
   * @return the directory for that {@code layerDigest}
   */
  Path getLayerDirectory(DescriptorDigest layerDigest) {
    return getLayersDirectory().resolve(layerDigest.getHash());
  }

  /**
   * Resolves the {@link #LOCAL_DIRECTORY} in the {@link #cacheDirectory}.
   *
   * @return the directory containing local base image layers
   */
  Path getLocalDirectory() {
    return cacheDirectory.resolve(LOCAL_DIRECTORY);
  }

  /**
   * Gets the directory to store the image manifest and configuration.
   *
   * @return the directory for the image manifest and configuration
   */
  Path getImagesDirectory() {
    return cacheDirectory.resolve(IMAGES_DIRECTORY);
  }

  /**
   * Gets the directory corresponding to the given image reference.
   *
   * @param imageReference the image reference
   * @return a path in the form of {@code
   *     (jib-cache)/images/registry[!port]/repository!(tag|digest-type!digest)}
   */
  Path getImageDirectory(ImageReference imageReference) {
    // Replace ':' and '@' with '!' to avoid directory-naming restrictions
    String replacedReference =
        imageReference.toStringWithQualifier().replace(':', '!').replace('@', '!');

    // Split image reference on '/' to build directory structure
    Iterable<String> directories = Splitter.on('/').split(replacedReference);
    Path destination = getImagesDirectory();
    for (String dir : directories) {
      destination = destination.resolve(dir);
    }
    return destination;
  }

  /**
   * Gets the directory to store temporary files.
   *
   * @return the directory for temporary files
   */
  Path getTemporaryDirectory() {
    return cacheDirectory.resolve(TEMPORARY_DIRECTORY);
  }

  /**
   * Resolves a file to use as a temporary file to write layer contents to.
   *
   * @param layerDirectory the directory in which to resolve the temporary layer file
   * @return the temporary layer file
   */
  Path getTemporaryLayerFile(Path layerDirectory) {
    Path temporaryLayerFile = layerDirectory.resolve(TEMPORARY_LAYER_FILE_NAME);
    temporaryLayerFile.toFile().deleteOnExit();
    return temporaryLayerFile;
  }
}
