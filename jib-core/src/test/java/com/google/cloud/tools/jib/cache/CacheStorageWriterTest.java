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

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.cloud.tools.jib.api.DescriptorDigest;
import com.google.cloud.tools.jib.api.ImageReference;
import com.google.cloud.tools.jib.api.InvalidImageReferenceException;
import com.google.cloud.tools.jib.api.LayerCompression;
import com.google.cloud.tools.jib.blob.Blob;
import com.google.cloud.tools.jib.blob.BlobDescriptor;
import com.google.cloud.tools.jib.blob.Blobs;
import com.google.cloud.tools.jib.filesystem.LockFile;
import com.google.cloud.tools.jib.image.LayerMediaTypes;
import com.google.cloud.tools.jib.image.json.BuildableManifestTemplate.ContentDescriptorTemplate;
import com.google.cloud.tools.jib.image.json.ContainerConfigurationTemplate;
import com.google.cloud.tools.jib.image.json.ImageMetadataTemplate;
import com.google.cloud.tools.jib.image.json.ManifestAndConfigTemplate;
import com.google.cloud.tools.jib.image.json.OciIndexTemplate;
import com.google.cloud.tools.jib.image.json.OciManifestTemplate;
import com.google.cloud.tools.jib.image.json.V21ManifestTemplate;
import com.google.cloud.tools.jib.image.json.V22ManifestListTemplate;
import com.google.cloud.tools.jib.image.json.V22ManifestListTemplate.ManifestDescriptorTemplate;
import com.google.cloud.tools.jib.image.json.V22ManifestTemplate;
import com.google.cloud.tools.jib.json.JsonTemplate;
import com.google.cloud.tools.jib.json.JsonTemplateMapper;
import com.google.common.io.ByteStreams;
import com.google.common.io.Resources;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.DigestException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import org.apache.commons.compress.compressors.CompressorException;
import org.apache.commons.compress.compressors.CompressorStreamFactory;
import org.hamcrest.CoreMatchers;
import org.hamcrest.MatcherAssert;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Tests for {@link CacheStorageWriter}. */
public class CacheStorageWriterTest {

  private static BlobDescriptor getDigest(Blob blob) throws IOException {
    return blob.writeTo(ByteStreams.nullOutputStream());
  }

  private static Blob compress(Blob blob) {
    // Don't use GzipCompressorOutputStream, which has different defaults than GZIPOutputStream
    return Blobs.from(
        outputStream -> {
          try (GZIPOutputStream compressorStream = new GZIPOutputStream(outputStream)) {
            blob.writeTo(compressorStream);
          }
        },
        false);
  }

  private static Blob compress(Blob blob, String compressorName) {
    return Blobs.from(
        outputStream -> {
          try (OutputStream compressorStream =
              CompressorStreamFactory.getSingleton()
                  .createCompressorOutputStream(compressorName, outputStream)) {
            blob.writeTo(compressorStream);
          } catch (CompressorException e) {
            throw new RuntimeException(e);
          }
        },
        false);
  }

  private static Blob decompress(Blob blob) throws IOException {
    try {
      return Blobs.from(
          CompressorStreamFactory.getSingleton()
              .createCompressorInputStream(new ByteArrayInputStream(Blobs.writeToByteArray(blob))));
    } catch (CompressorException e) {
      throw new IOException(e);
    }
  }

  private static <T extends JsonTemplate> T loadJsonResource(String path, Class<T> jsonClass)
      throws URISyntaxException, IOException {
    return JsonTemplateMapper.readJsonFromFile(
        Paths.get(Resources.getResource(path).toURI()), jsonClass);
  }

  private static String readString(Path file) throws IOException {
    return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
  }

  private static List<String> listFileNames(Path directory) throws IOException {
    try (Stream<Path> files = Files.list(directory)) {
      return files.map(file -> file.getFileName().toString()).collect(Collectors.toList());
    }
  }

  @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

  private CacheStorageFiles cacheStorageFiles;
  private CacheStorageWriter cacheStorageWriter;
  private Path cacheRoot;

  @Before
  public void setUp() throws IOException {
    cacheRoot = temporaryFolder.newFolder().toPath();
    cacheStorageFiles = new CacheStorageFiles(cacheRoot);
    cacheStorageWriter = new CacheStorageWriter(cacheStorageFiles);
  }

  @Test
  public void testWriteCompressed() throws IOException {
    Blob uncompressedLayerBlob = Blobs.from("uncompressedLayerBlob");
    Blob compressedLayerBlob = compress(uncompressedLayerBlob);
    CachedLayer cachedLayer =
        cacheStorageWriter.writeCompressed(compressedLayerBlob, LayerMediaTypes.DOCKER_GZIP, null);

    verifyCachedLayer(cachedLayer, uncompressedLayerBlob, compressedLayerBlob);
  }

  @Test
  public void testWriteZstdCompressed() throws IOException {
    Blob uncompressedLayerBlob = Blobs.from("uncompressedLayerBlob");
    Blob compressedLayerBlob = compress(uncompressedLayerBlob, CompressorStreamFactory.ZSTANDARD);

    CachedLayer cachedLayer =
        cacheStorageWriter.writeCompressed(compressedLayerBlob, LayerMediaTypes.OCI_ZSTD, null);

    verifyCachedLayer(cachedLayer, uncompressedLayerBlob, compressedLayerBlob);
  }

  @Test(expected = IOException.class)
  public void testWriteCompressWhenUncompressed() throws IOException {
    Blob uncompressedLayerBlob = Blobs.from("uncompressedLayerBlob");
    // The detection of compression algorithm will fail
    cacheStorageWriter.writeCompressed(uncompressedLayerBlob, LayerMediaTypes.DOCKER_GZIP, null);
  }

  @Test
  public void testWriteCompressed_uncompressedUsesConfigDiffId() throws IOException {
    Blob uncompressedLayerBlob = Blobs.from("uncompressedLayerBlob");
    DescriptorDigest configDiffId = getDigest(uncompressedLayerBlob).getDigest();

    CachedLayer cachedLayer =
        cacheStorageWriter.writeCompressed(
            uncompressedLayerBlob, LayerMediaTypes.OCI_TAR, configDiffId);

    Assert.assertEquals(configDiffId, cachedLayer.getDiffId());
    Assert.assertEquals(configDiffId, cachedLayer.getDigest());
    Assert.assertEquals("application/vnd.oci.image.layer.v1.tar", cachedLayer.getMediaType());
  }

  @Test
  public void testWriteCompressed_zstdWithoutDecoderUsesConfigDiffId() throws IOException {
    Blob uncompressedLayerBlob = Blobs.from("uncompressedLayerBlob");
    Blob compressedLayerBlob = compress(uncompressedLayerBlob, CompressorStreamFactory.ZSTANDARD);
    DescriptorDigest configDiffId = getDigest(uncompressedLayerBlob).getDigest();

    CachedLayer cachedLayer =
        new CacheStorageWriter(cacheStorageFiles, () -> false)
            .writeCompressed(compressedLayerBlob, LayerMediaTypes.OCI_ZSTD, configDiffId);

    Assert.assertEquals(configDiffId, cachedLayer.getDiffId());
    Assert.assertEquals(getDigest(compressedLayerBlob).getDigest(), cachedLayer.getDigest());
  }

  @Test
  public void testWriteCompressed_zstdWithoutDecoderAndWithoutConfigDiffId() throws IOException {
    Blob compressedLayerBlob =
        compress(Blobs.from("uncompressedLayerBlob"), CompressorStreamFactory.ZSTANDARD);
    CacheStorageWriter writerWithoutZstd = new CacheStorageWriter(cacheStorageFiles, () -> false);

    IOException exception =
        assertThrows(
            IOException.class,
            () ->
                writerWithoutZstd.writeCompressed(
                    compressedLayerBlob, LayerMediaTypes.OCI_ZSTD, null));

    Assert.assertEquals(
        "Cannot decompress the zstd-compressed layer "
            + getDigest(compressedLayerBlob).getDigest()
            + ": no decoder is available; com.github.luben:zstd-jni is needed to decompress it",
        exception.getMessage());
  }

  @Test
  public void testWriteCompressed_sniffedDiffIdWinsOverConfigDiffId() throws IOException {
    Blob uncompressedLayerBlob = Blobs.from("uncompressedLayerBlob");
    DescriptorDigest configDiffId = getDigest(Blobs.from("unrelated")).getDigest();

    CachedLayer cachedLayer =
        cacheStorageWriter.writeCompressed(
            compress(uncompressedLayerBlob), LayerMediaTypes.DOCKER_GZIP, configDiffId);

    Assert.assertEquals(getDigest(uncompressedLayerBlob).getDigest(), cachedLayer.getDiffId());
  }

  @Test
  public void testWriteCompressed_zstdDeclaredAsGzipKeepsDeclaredMediaType() throws IOException {
    Blob uncompressedLayerBlob = Blobs.from("uncompressedLayerBlob");

    CachedLayer cachedLayer =
        cacheStorageWriter.writeCompressed(
            compress(uncompressedLayerBlob, CompressorStreamFactory.ZSTANDARD),
            LayerMediaTypes.DOCKER_GZIP,
            null);

    Assert.assertEquals(
        "application/vnd.docker.image.rootfs.diff.tar.gzip", cachedLayer.getMediaType());
    Assert.assertEquals(getDigest(uncompressedLayerBlob).getDigest(), cachedLayer.getDiffId());
  }

  @Test
  public void testWriteCompressed_unknownDeclaredTypeIsKept() throws IOException {
    CachedLayer cachedLayer =
        cacheStorageWriter.writeCompressed(
            compress(Blobs.from("uncompressedLayerBlob")),
            "application/vnd.oci.image.layer.v1.tar+foo",
            null);

    Assert.assertEquals("application/vnd.oci.image.layer.v1.tar+foo", cachedLayer.getMediaType());
  }

  @Test
  public void testWriteUncompressed() throws IOException {
    Blob uncompressedLayerBlob = Blobs.from("uncompressedLayerBlob");
    DescriptorDigest layerDigest = getDigest(compress(uncompressedLayerBlob)).getDigest();
    DescriptorDigest selector = getDigest(Blobs.from("selector")).getDigest();

    CachedLayer cachedLayer =
        cacheStorageWriter.writeUncompressed(
            uncompressedLayerBlob, LayerCompression.GZIP, selector);

    verifyCachedLayer(cachedLayer, uncompressedLayerBlob, compress(uncompressedLayerBlob));

    // Verifies that the files are present.
    Path selectorFile = cacheStorageFiles.getSelectorFile(selector);
    Assert.assertTrue(Files.exists(selectorFile));
    Assert.assertEquals(layerDigest.getHash(), Blobs.writeToString(Blobs.from(selectorFile)));
  }

  @Test
  public void testWriteTarLayer() throws IOException, CacheCorruptedException {
    Blob uncompressedLayerBlob = Blobs.from("uncompressedLayerBlob");
    DescriptorDigest diffId = getDigest(uncompressedLayerBlob).getDigest();

    CachedLayer cachedLayer =
        cacheStorageWriter.writeTarLayer(
            diffId, compress(uncompressedLayerBlob), LayerCompression.GZIP);

    BlobDescriptor layerBlobDescriptor = getDigest(compress(uncompressedLayerBlob));

    // Verifies cachedLayer is correct.
    Assert.assertEquals(layerBlobDescriptor.getDigest(), cachedLayer.getDigest());
    Assert.assertEquals(diffId, cachedLayer.getDiffId());
    Assert.assertEquals(layerBlobDescriptor.getSize(), cachedLayer.getSize());
    Assert.assertArrayEquals(
        Blobs.writeToByteArray(uncompressedLayerBlob),
        Blobs.writeToByteArray(decompress(cachedLayer.getBlob())));

    // Verifies that the files are present.
    Assert.assertTrue(
        Files.exists(
            cacheStorageFiles
                .getLocalDirectory()
                .resolve(cachedLayer.getDiffId().getHash())
                .resolve(cachedLayer.getDigest().getHash())));
    Assert.assertEquals(
        "gzip",
        readString(
            cacheStorageFiles
                .getLocalDirectory()
                .resolve(diffId.getHash())
                .resolve("compression")));
    Assert.assertEquals("application/vnd.oci.image.layer.v1.tar+gzip", cachedLayer.getMediaType());
  }

  @Test
  public void testWriteUncompressed_writesCompressionFile() throws IOException {
    CachedLayer cachedLayer =
        cacheStorageWriter.writeUncompressed(Blobs.from("layer"), LayerCompression.GZIP, null);

    Path layerDirectory = cacheStorageFiles.getLayerDirectory(cachedLayer.getDigest());
    Assert.assertEquals("gzip", readString(layerDirectory.resolve("compression")));
    Assert.assertEquals("application/vnd.oci.image.layer.v1.tar+gzip", cachedLayer.getMediaType());
  }

  @Test
  public void testWriteUncompressed_zstd() throws IOException {
    CachedLayer cachedLayer =
        cacheStorageWriter.writeUncompressed(Blobs.from("layer"), LayerCompression.ZSTD, null);

    Assert.assertEquals("application/vnd.oci.image.layer.v1.tar+zstd", cachedLayer.getMediaType());
    Assert.assertEquals("layer", Blobs.writeToString(decompress(cachedLayer.getBlob())));
    Assert.assertEquals(getDigest(Blobs.from("layer")).getDigest(), cachedLayer.getDiffId());
    Path layerDirectory = cacheStorageFiles.getLayerDirectory(cachedLayer.getDigest());
    Assert.assertEquals("zstd", readString(layerDirectory.resolve("compression")));
  }

  @Test
  public void testWriteUncompressed_none() throws IOException {
    CachedLayer cachedLayer =
        cacheStorageWriter.writeUncompressed(Blobs.from("layer"), LayerCompression.NONE, null);

    Assert.assertEquals("application/vnd.oci.image.layer.v1.tar", cachedLayer.getMediaType());
    Assert.assertEquals(cachedLayer.getDiffId(), cachedLayer.getDigest());
    Assert.assertEquals("layer", Blobs.writeToString(cachedLayer.getBlob()));
  }

  @Test
  public void testWriteUncompressed_invalidEntryIsReplaced() throws IOException {
    CachedLayer cachedLayer =
        cacheStorageWriter.writeUncompressed(Blobs.from("layer"), LayerCompression.GZIP, null);
    Path layerDirectory = cacheStorageFiles.getLayerDirectory(cachedLayer.getDigest());
    // A layer cached before the compression file existed.
    Files.delete(layerDirectory.resolve("compression"));
    Files.createFile(layerDirectory.resolve("marker"));

    CachedLayer rewrittenLayer =
        cacheStorageWriter.writeUncompressed(Blobs.from("layer"), LayerCompression.GZIP, null);

    Assert.assertEquals(cachedLayer.getDigest(), rewrittenLayer.getDigest());
    assertThat(listFileNames(layerDirectory))
        .containsExactly(cachedLayer.getDiffId().getHash(), "compression");
    Assert.assertEquals("gzip", readString(layerDirectory.resolve("compression")));
    assertThat(listFileNames(cacheStorageFiles.getTemporaryDirectory())).isEmpty();
  }

  @Test
  public void testWriteUncompressed_validEntryIsKept() throws IOException {
    CachedLayer cachedLayer =
        cacheStorageWriter.writeUncompressed(Blobs.from("layer"), LayerCompression.GZIP, null);
    Path layerDirectory = cacheStorageFiles.getLayerDirectory(cachedLayer.getDigest());
    Files.createFile(layerDirectory.resolve("marker"));

    cacheStorageWriter.writeUncompressed(Blobs.from("layer"), LayerCompression.GZIP, null);

    Assert.assertTrue(Files.exists(layerDirectory.resolve("marker")));
    Assert.assertEquals("gzip", readString(layerDirectory.resolve("compression")));
  }

  @Test
  public void testWriteUncompressed_entryWithOtherCompressionIsReplaced() throws IOException {
    CachedLayer cachedLayer =
        cacheStorageWriter.writeUncompressed(Blobs.from("layer"), LayerCompression.GZIP, null);
    Path layerDirectory = cacheStorageFiles.getLayerDirectory(cachedLayer.getDigest());
    Files.write(layerDirectory.resolve("compression"), "zstd".getBytes(StandardCharsets.UTF_8));
    Files.createFile(layerDirectory.resolve("marker"));

    cacheStorageWriter.writeUncompressed(Blobs.from("layer"), LayerCompression.GZIP, null);

    assertThat(listFileNames(layerDirectory))
        .containsExactly(cachedLayer.getDiffId().getHash(), "compression");
    Assert.assertEquals("gzip", readString(layerDirectory.resolve("compression")));
    assertThat(listFileNames(cacheStorageFiles.getTemporaryDirectory())).isEmpty();
  }

  @Test
  public void testWriteUncompressed_waitsForReplaceLock()
      throws IOException, InterruptedException, ExecutionException, TimeoutException {
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<CachedLayer> future;
      try (LockFile ignored =
          LockFile.lock(cacheStorageFiles.getCacheDirectory().resolve("lock"))) {
        future =
            executor.submit(
                () ->
                    cacheStorageWriter.writeUncompressed(
                        Blobs.from("layer"), LayerCompression.GZIP, null));
        assertThrows(TimeoutException.class, () -> future.get(500, TimeUnit.MILLISECONDS));
      }

      CachedLayer cachedLayer = future.get(10, TimeUnit.SECONDS);
      Path layerDirectory = cacheStorageFiles.getLayerDirectory(cachedLayer.getDigest());
      Assert.assertEquals("gzip", readString(layerDirectory.resolve("compression")));
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void testWriteTarLayer_keepsGzipEntryWhenZstdRequested()
      throws IOException, CacheCorruptedException {
    Blob uncompressed = Blobs.from("uncompressedLayerBlob");
    DescriptorDigest diffId = getDigest(uncompressed).getDigest();
    DescriptorDigest gzipDigest = getDigest(compress(uncompressed)).getDigest();
    cacheStorageWriter.writeTarLayer(diffId, compress(uncompressed), LayerCompression.GZIP);

    CachedLayer cachedLayer =
        cacheStorageWriter.writeTarLayer(
            diffId,
            compress(uncompressed, CompressorStreamFactory.ZSTANDARD),
            LayerCompression.ZSTD);

    Assert.assertEquals("application/vnd.oci.image.layer.v1.tar+gzip", cachedLayer.getMediaType());
    Assert.assertEquals(gzipDigest, cachedLayer.getDigest());
    Path layerDirectory = cacheStorageFiles.getLocalDirectory().resolve(diffId.getHash());
    assertThat(listFileNames(layerDirectory)).containsExactly(gzipDigest.getHash(), "compression");
    Assert.assertEquals("gzip", readString(layerDirectory.resolve("compression")));
  }

  @Test
  public void testWriteTarLayer_invalidEntryIsReplaced()
      throws IOException, CacheCorruptedException {
    Blob uncompressed = Blobs.from("uncompressedLayerBlob");
    DescriptorDigest diffId = getDigest(uncompressed).getDigest();
    cacheStorageWriter.writeTarLayer(diffId, compress(uncompressed), LayerCompression.GZIP);
    Path layerDirectory = cacheStorageFiles.getLocalDirectory().resolve(diffId.getHash());
    Files.delete(layerDirectory.resolve("compression"));

    CachedLayer cachedLayer =
        cacheStorageWriter.writeTarLayer(diffId, uncompressed, LayerCompression.NONE);

    assertThat(listFileNames(layerDirectory)).containsExactly(diffId.getHash(), "compression");
    Assert.assertEquals("none", readString(layerDirectory.resolve("compression")));
    Assert.assertEquals("application/vnd.oci.image.layer.v1.tar", cachedLayer.getMediaType());
    Assert.assertEquals("uncompressedLayerBlob", Blobs.writeToString(cachedLayer.getBlob()));
    assertThat(listFileNames(cacheStorageFiles.getTemporaryDirectory())).isEmpty();
  }

  @Test
  public void testWriteTarLayer_emptyCompressionFileIsReplaced()
      throws IOException, CacheCorruptedException {
    Blob uncompressed = Blobs.from("uncompressedLayerBlob");
    DescriptorDigest diffId = getDigest(uncompressed).getDigest();
    cacheStorageWriter.writeTarLayer(diffId, compress(uncompressed), LayerCompression.GZIP);
    Path layerDirectory = cacheStorageFiles.getLocalDirectory().resolve(diffId.getHash());
    Files.write(layerDirectory.resolve("compression"), new byte[0]);

    CachedLayer cachedLayer =
        cacheStorageWriter.writeTarLayer(diffId, uncompressed, LayerCompression.NONE);

    assertThat(listFileNames(layerDirectory)).containsExactly(diffId.getHash(), "compression");
    Assert.assertEquals("none", readString(layerDirectory.resolve("compression")));
    Assert.assertEquals("application/vnd.oci.image.layer.v1.tar", cachedLayer.getMediaType());
  }

  @Test
  public void testWriteMetadata_v21()
      throws IOException, URISyntaxException, InvalidImageReferenceException {
    V21ManifestTemplate v21Manifest =
        loadJsonResource("core/json/v21manifest.json", V21ManifestTemplate.class);
    ImageReference imageReference = ImageReference.parse("image.reference/project/thing:tag");

    ManifestAndConfigTemplate manifestAndConfig = new ManifestAndConfigTemplate(v21Manifest, null);
    cacheStorageWriter.writeMetadata(
        imageReference, new ImageMetadataTemplate(null, Arrays.asList(manifestAndConfig)));

    Path savedMetadataPath =
        cacheRoot.resolve("images/image.reference/project/thing!tag/manifests_configs.json");
    Assert.assertTrue(Files.exists(savedMetadataPath));

    ImageMetadataTemplate savedMetadata =
        JsonTemplateMapper.readJsonFromFile(savedMetadataPath, ImageMetadataTemplate.class);
    Assert.assertNull(savedMetadata.getManifestList());
    Assert.assertEquals(1, savedMetadata.getManifestsAndConfigs().size());

    ManifestAndConfigTemplate savedManifestAndConfig =
        savedMetadata.getManifestsAndConfigs().get(0);
    Assert.assertNull(savedManifestAndConfig.getConfig());

    V21ManifestTemplate savedManifest = (V21ManifestTemplate) savedManifestAndConfig.getManifest();
    Assert.assertEquals(
        "ppc64le", savedManifest.getContainerConfiguration().get().getArchitecture());
  }

  @Test
  public void testWriteMetadata_v22()
      throws IOException, URISyntaxException, InvalidImageReferenceException {
    ContainerConfigurationTemplate containerConfig =
        loadJsonResource("core/json/containerconfig.json", ContainerConfigurationTemplate.class);
    V22ManifestTemplate manifest1 =
        loadJsonResource("core/json/v22manifest.json", V22ManifestTemplate.class);
    V22ManifestTemplate manifest2 =
        loadJsonResource(
            "core/json/v22manifest_optional_properties.json", V22ManifestTemplate.class);
    V22ManifestListTemplate manifestList =
        loadJsonResource("core/json/v22manifest_list.json", V22ManifestListTemplate.class);

    ImageReference imageReference = ImageReference.parse("image.reference/project/thing:tag");

    List<ManifestAndConfigTemplate> manifestsAndConfigs =
        Arrays.asList(
            new ManifestAndConfigTemplate(manifest1, containerConfig, "sha256:digest"),
            new ManifestAndConfigTemplate(manifest2, containerConfig, "sha256:digest"));
    cacheStorageWriter.writeMetadata(
        imageReference, new ImageMetadataTemplate(manifestList, manifestsAndConfigs));

    Path savedMetadataPath =
        cacheRoot.resolve("images/image.reference/project/thing!tag/manifests_configs.json");
    Assert.assertTrue(Files.exists(savedMetadataPath));

    ImageMetadataTemplate savedMetadata =
        JsonTemplateMapper.readJsonFromFile(savedMetadataPath, ImageMetadataTemplate.class);

    MatcherAssert.assertThat(
        savedMetadata.getManifestList(), CoreMatchers.instanceOf(V22ManifestListTemplate.class));
    List<ManifestDescriptorTemplate> savedManifestDescriptors =
        ((V22ManifestListTemplate) savedMetadata.getManifestList()).getManifests();

    Assert.assertEquals(3, savedManifestDescriptors.size());
    Assert.assertEquals(
        "sha256:e692418e4cbaf90ca69d05a66403747baa33ee08806650b51fab815ad7fc331f",
        savedManifestDescriptors.get(0).getDigest());
    Assert.assertEquals(
        "sha256:5b0bcabd1ed22e9fb1310cf6c2dec7cdef19f0ad69efa1f392e94a4333501270",
        savedManifestDescriptors.get(1).getDigest());
    Assert.assertEquals(
        "sha256:cccbcabd1ed22e9fb1310cf6c2dec7cdef19f0ad69efa1f392e94a4333501999",
        savedManifestDescriptors.get(2).getDigest());

    Assert.assertEquals(2, savedMetadata.getManifestsAndConfigs().size());
    ManifestAndConfigTemplate savedManifestAndConfig1 =
        savedMetadata.getManifestsAndConfigs().get(0);
    ManifestAndConfigTemplate savedManifestAndConfig2 =
        savedMetadata.getManifestsAndConfigs().get(1);

    V22ManifestTemplate savedManifest1 =
        (V22ManifestTemplate) savedManifestAndConfig1.getManifest();
    V22ManifestTemplate savedManifest2 =
        (V22ManifestTemplate) savedManifestAndConfig2.getManifest();
    Assert.assertEquals(2, savedManifest1.getSchemaVersion());
    Assert.assertEquals(2, savedManifest2.getSchemaVersion());

    Assert.assertEquals(1, savedManifest1.getLayers().size());
    Assert.assertEquals(
        "4945ba5011739b0b98c4a41afe224e417f47c7c99b2ce76830999c9a0861b236",
        savedManifest1.getLayers().get(0).getDigest().getHash());
    Assert.assertEquals(
        Arrays.asList(
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"),
        savedManifest2.getLayers().stream()
            .map(layer -> layer.getDigest().getHash())
            .collect(Collectors.toList()));

    Assert.assertEquals(
        "8c662931926fa990b41da3c9f42663a537ccd498130030f9149173a0493832ad",
        savedManifest1.getContainerConfiguration().getDigest().getHash());
    Assert.assertEquals(
        "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        savedManifest2.getContainerConfiguration().getDigest().getHash());

    Assert.assertEquals("wasm", savedManifestAndConfig1.getConfig().getArchitecture());
    Assert.assertEquals("wasm", savedManifestAndConfig2.getConfig().getArchitecture());
  }

  @Test
  public void testWriteMetadata_oci()
      throws URISyntaxException, IOException, InvalidImageReferenceException {
    ContainerConfigurationTemplate containerConfig =
        loadJsonResource("core/json/containerconfig.json", ContainerConfigurationTemplate.class);
    OciManifestTemplate manifest =
        loadJsonResource("core/json/ocimanifest.json", OciManifestTemplate.class);
    OciIndexTemplate ociIndex = loadJsonResource("core/json/ociindex.json", OciIndexTemplate.class);

    ImageReference imageReference = ImageReference.parse("image.reference/project/thing:tag");

    cacheStorageWriter.writeMetadata(
        imageReference,
        new ImageMetadataTemplate(
            ociIndex,
            Arrays.asList(
                new ManifestAndConfigTemplate(manifest, containerConfig, "sha256:digest"))));

    Path savedMetadataPath =
        cacheRoot.resolve("images/image.reference/project/thing!tag/manifests_configs.json");
    Assert.assertTrue(Files.exists(savedMetadataPath));

    ImageMetadataTemplate savedMetadata =
        JsonTemplateMapper.readJsonFromFile(savedMetadataPath, ImageMetadataTemplate.class);

    MatcherAssert.assertThat(
        savedMetadata.getManifestList(), CoreMatchers.instanceOf(OciIndexTemplate.class));
    List<? extends ContentDescriptorTemplate> savedManifestDescriptors =
        ((OciIndexTemplate) savedMetadata.getManifestList()).getManifests();

    Assert.assertEquals(1, savedManifestDescriptors.size());
    Assert.assertEquals(
        "8c662931926fa990b41da3c9f42663a537ccd498130030f9149173a0493832ad",
        savedManifestDescriptors.get(0).getDigest().getHash());

    Assert.assertEquals(1, savedMetadata.getManifestsAndConfigs().size());
    ManifestAndConfigTemplate savedManifestAndConfig =
        savedMetadata.getManifestsAndConfigs().get(0);

    OciManifestTemplate savedManifest1 = (OciManifestTemplate) savedManifestAndConfig.getManifest();
    Assert.assertEquals(2, savedManifest1.getSchemaVersion());

    Assert.assertEquals(1, savedManifest1.getLayers().size());
    Assert.assertEquals(
        "4945ba5011739b0b98c4a41afe224e417f47c7c99b2ce76830999c9a0861b236",
        savedManifest1.getLayers().get(0).getDigest().getHash());

    Assert.assertEquals(
        "8c662931926fa990b41da3c9f42663a537ccd498130030f9149173a0493832ad",
        savedManifest1.getContainerConfiguration().getDigest().getHash());

    Assert.assertEquals("wasm", savedManifestAndConfig.getConfig().getArchitecture());
  }

  @Test
  public void testWriteLocalConfig() throws IOException, URISyntaxException, DigestException {
    ContainerConfigurationTemplate containerConfigurationTemplate =
        loadJsonResource("core/json/containerconfig.json", ContainerConfigurationTemplate.class);

    cacheStorageWriter.writeLocalConfig(
        DescriptorDigest.fromHash(
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"),
        containerConfigurationTemplate);

    Path savedConfigPath =
        cacheStorageFiles
            .getLocalDirectory()
            .resolve("config")
            .resolve("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
    Assert.assertTrue(Files.exists(savedConfigPath));
    ContainerConfigurationTemplate savedContainerConfig =
        JsonTemplateMapper.readJsonFromFile(savedConfigPath, ContainerConfigurationTemplate.class);
    Assert.assertEquals("wasm", savedContainerConfig.getArchitecture());
  }

  @Test
  public void testMoveIfDoesNotExist_exceptionAfterFailure() {
    Exception exception =
        assertThrows(
            IOException.class,
            () -> CacheStorageWriter.moveIfDoesNotExist(Paths.get("foo"), Paths.get("bar")));
    assertThat(exception)
        .hasMessageThat()
        .contains(
            "unable to move: foo to bar; such failures are often caused by interference from "
                + "antivirus");
    assertThat(exception).hasCauseThat().isInstanceOf(NoSuchFileException.class);
    assertThat(exception.getCause()).hasMessageThat().isEqualTo("foo");
  }

  private void verifyCachedLayer(
      CachedLayer cachedLayer, Blob uncompressedLayerBlob, Blob compressedLayerBlob)
      throws IOException {
    BlobDescriptor layerBlobDescriptor = getDigest(compressedLayerBlob);
    DescriptorDigest layerDiffId = getDigest(uncompressedLayerBlob).getDigest();

    // Verifies cachedLayer is correct.
    Assert.assertEquals(layerBlobDescriptor.getDigest(), cachedLayer.getDigest());
    Assert.assertEquals(layerDiffId, cachedLayer.getDiffId());
    Assert.assertEquals(layerBlobDescriptor.getSize(), cachedLayer.getSize());
    Assert.assertArrayEquals(
        Blobs.writeToByteArray(uncompressedLayerBlob),
        Blobs.writeToByteArray(decompress(cachedLayer.getBlob())));

    // Verifies that the files are present.
    Assert.assertTrue(
        Files.exists(
            cacheStorageFiles.getLayerFile(cachedLayer.getDigest(), cachedLayer.getDiffId())));
  }
}
