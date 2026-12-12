/*
 * Copyright 2019 Google LLC.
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

package com.google.cloud.tools.jib.builder.steps;

import com.google.cloud.tools.jib.api.CacheDirectoryCreationException;
import com.google.cloud.tools.jib.api.DescriptorDigest;
import com.google.cloud.tools.jib.api.ImageDetails;
import com.google.cloud.tools.jib.api.LayerCompression;
import com.google.cloud.tools.jib.blob.BlobDescriptor;
import com.google.cloud.tools.jib.blob.Blobs;
import com.google.cloud.tools.jib.builder.ProgressEventDispatcher;
import com.google.cloud.tools.jib.builder.steps.LocalBaseImageSteps.LocalImage;
import com.google.cloud.tools.jib.builder.steps.PullBaseImageStep.ImagesAndRegistryClient;
import com.google.cloud.tools.jib.cache.Cache;
import com.google.cloud.tools.jib.cache.CacheCorruptedException;
import com.google.cloud.tools.jib.configuration.BuildContext;
import com.google.cloud.tools.jib.docker.CliDockerClient;
import com.google.cloud.tools.jib.event.EventHandlers;
import com.google.cloud.tools.jib.filesystem.TempDirectoryProvider;
import com.google.cloud.tools.jib.hash.Digests;
import com.google.cloud.tools.jib.image.Layer;
import com.google.cloud.tools.jib.image.LayerMediaTypes;
import com.google.cloud.tools.jib.image.ReferenceLayer;
import com.google.cloud.tools.jib.image.json.ContainerConfigurationTemplate;
import com.google.cloud.tools.jib.json.JsonTemplateMapper;
import com.google.common.collect.ImmutableList;
import com.google.common.io.ByteStreams;
import com.google.common.io.Resources;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.MoreExecutors;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.DigestException;
import java.util.List;
import java.util.Optional;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.CompressorException;
import org.apache.commons.compress.compressors.CompressorStreamFactory;
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.MockitoJUnitRunner;

@RunWith(MockitoJUnitRunner.class)
public class LocalBaseImageStepsTest {

  @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

  private final TempDirectoryProvider tempDirectoryProvider = new TempDirectoryProvider();

  @Mock private BuildContext buildContext;
  @Mock private EventHandlers eventHandlers;
  @Mock private ProgressEventDispatcher.Factory progressEventDispatcherFactory;
  @Mock private ProgressEventDispatcher progressEventDispatcher;
  @Mock private ProgressEventDispatcher.Factory childFactory;
  @Mock private ProgressEventDispatcher childDispatcher;

  private Path cacheDirectory;

  private static Path getResource(String resource) throws URISyntaxException {
    return Paths.get(Resources.getResource(resource).toURI());
  }

  private static byte[] tarWithEntry(String name, String content) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (TarArchiveOutputStream out = new TarArchiveOutputStream(bytes)) {
      addEntry(out, name, content.getBytes(StandardCharsets.UTF_8));
    }
    return bytes.toByteArray();
  }

  private static void addEntry(TarArchiveOutputStream out, String name, byte[] content)
      throws IOException {
    TarArchiveEntry entry = new TarArchiveEntry(name);
    entry.setSize(content.length);
    out.putArchiveEntry(entry);
    out.write(content);
    out.closeArchiveEntry();
  }

  private static byte[] compress(String compressorName, byte[] content) throws IOException {
    ByteArrayOutputStream compressed = new ByteArrayOutputStream();
    try (OutputStream compressorStream =
        CompressorStreamFactory.getSingleton()
            .createCompressorOutputStream(compressorName, compressed)) {
      compressorStream.write(content);
    } catch (CompressorException ex) {
      throw new IOException(ex);
    }
    return compressed.toByteArray();
  }

  private static DescriptorDigest digestOf(byte[] content) throws IOException {
    return Digests.computeDigest(new ByteArrayInputStream(content)).getDigest();
  }

  private Path dockerTar(byte[][] uncompressedTars, byte[][] layerFiles) throws IOException {
    StringBuilder layerNames = new StringBuilder();
    StringBuilder diffIds = new StringBuilder();
    for (int index = 0; index < layerFiles.length; index++) {
      String separator = index == 0 ? "" : ",";
      layerNames.append(separator).append('"').append(index).append(".tar\"");
      diffIds.append(separator).append('"').append(digestOf(uncompressedTars[index])).append('"');
    }
    String manifest =
        "[{\"Config\":\"config.json\",\"RepoTags\":[],\"Layers\":[" + layerNames + "]}]";
    String config =
        "{\"architecture\":\"amd64\",\"os\":\"linux\","
            + "\"rootfs\":{\"type\":\"layers\",\"diff_ids\":["
            + diffIds
            + "]}}";

    Path tar = temporaryFolder.newFile().toPath();
    try (TarArchiveOutputStream out = new TarArchiveOutputStream(Files.newOutputStream(tar))) {
      addEntry(out, "manifest.json", manifest.getBytes(StandardCharsets.UTF_8));
      addEntry(out, "config.json", config.getBytes(StandardCharsets.UTF_8));
      for (int index = 0; index < layerFiles.length; index++) {
        addEntry(out, index + ".tar", layerFiles[index]);
      }
    }
    return tar;
  }

  @Before
  public void setup() throws IOException, CacheDirectoryCreationException {
    Mockito.when(buildContext.getExecutorService())
        .thenReturn(MoreExecutors.newDirectExecutorService());
    cacheDirectory = temporaryFolder.newFolder().toPath();
    Mockito.when(buildContext.getBaseImageLayersCache())
        .thenReturn(Cache.withDirectory(cacheDirectory));
    Mockito.when(buildContext.getLayerCompression()).thenReturn(LayerCompression.GZIP);
    Mockito.when(buildContext.getEventHandlers()).thenReturn(eventHandlers);
    Mockito.when(progressEventDispatcherFactory.create(Mockito.anyString(), Mockito.anyLong()))
        .thenReturn(progressEventDispatcher);
    Mockito.when(progressEventDispatcher.newChildProducer()).thenReturn(childFactory);
    Mockito.when(childFactory.create(Mockito.anyString(), Mockito.anyLong()))
        .thenReturn(childDispatcher);
  }

  @After
  public void tearDown() {
    tempDirectoryProvider.close();
  }

  @Test
  public void testCacheDockerImageTar_validDocker() throws Exception {
    Path dockerBuild = getResource("core/extraction/docker-save.tar");
    LocalImage result =
        LocalBaseImageSteps.cacheDockerImageTar(
            buildContext, dockerBuild, progressEventDispatcherFactory, tempDirectoryProvider);

    Mockito.verify(progressEventDispatcher, Mockito.times(2)).newChildProducer();
    Assert.assertEquals(2, result.layers.size());
    Assert.assertEquals(
        "5e701122d3347fae0758cd5b7f0692c686fcd07b0e7fd9c4a125fbdbbedc04dd",
        result.layers.get(0).get().getDiffId().getHash());
    Assert.assertEquals(
        "0011328ac5dfe3dde40c7c5e0e00c98d1833a3aeae2bfb668cf9eb965c229c7f",
        result.layers.get(0).get().getBlobDescriptor().getDigest().getHash());
    Assert.assertEquals(
        "f1ac3015bcbf0ada4750d728626eb10f0f585199e2b667dcd79e49f0e926178e",
        result.layers.get(1).get().getDiffId().getHash());
    Assert.assertEquals(
        "c10ef24a5cef5092bbcb5a5666721cff7b86ce978c203a958d1fc86ee6c19f94",
        result.layers.get(1).get().getBlobDescriptor().getDigest().getHash());
    Assert.assertEquals(2, result.configurationTemplate.getLayerCount());
  }

  @Test
  public void testCacheDockerImageTar_validTar() throws Exception {
    Path tarBuild = getResource("core/extraction/jib-image.tar");
    LocalImage result =
        LocalBaseImageSteps.cacheDockerImageTar(
            buildContext, tarBuild, progressEventDispatcherFactory, tempDirectoryProvider);

    Mockito.verify(progressEventDispatcher, Mockito.times(2)).newChildProducer();
    Assert.assertEquals(2, result.layers.size());
    Assert.assertEquals(
        "5e701122d3347fae0758cd5b7f0692c686fcd07b0e7fd9c4a125fbdbbedc04dd",
        result.layers.get(0).get().getDiffId().getHash());
    Assert.assertEquals(
        "0011328ac5dfe3dde40c7c5e0e00c98d1833a3aeae2bfb668cf9eb965c229c7f",
        result.layers.get(0).get().getBlobDescriptor().getDigest().getHash());
    Assert.assertEquals(
        "f1ac3015bcbf0ada4750d728626eb10f0f585199e2b667dcd79e49f0e926178e",
        result.layers.get(1).get().getDiffId().getHash());
    Assert.assertEquals(
        "c10ef24a5cef5092bbcb5a5666721cff7b86ce978c203a958d1fc86ee6c19f94",
        result.layers.get(1).get().getBlobDescriptor().getDigest().getHash());
    Assert.assertEquals(2, result.configurationTemplate.getLayerCount());
  }

  @Test
  public void testGetCachedDockerImage()
      throws IOException, DigestException, CacheDirectoryCreationException, CacheCorruptedException,
          URISyntaxException {
    String dockerInspectJson =
        "{\"Size\": 0,"
            + "\"Id\": \"sha256:066872f17ae819f846a6d5abcfc3165abe13fb0a157640fa8cb7af81077670c0\","
            + "\"RootFS\": { \"Layers\": ["
            + "  \"sha256:5e701122d3347fae0758cd5b7f0692c686fcd07b0e7fd9c4a125fbdbbedc04dd\","
            + "  \"sha256:f1ac3015bcbf0ada4750d728626eb10f0f585199e2b667dcd79e49f0e926178e\" ] } }";
    ImageDetails dockerImageDetails =
        JsonTemplateMapper.readJson(dockerInspectJson, CliDockerClient.DockerImageDetails.class);
    Path cachePath = temporaryFolder.newFolder("cache").toPath();
    Files.createDirectories(cachePath.resolve("local/config"));
    Cache cache = Cache.withDirectory(cachePath);

    // Image not in cache
    Optional<LocalImage> localImage =
        LocalBaseImageSteps.getCachedDockerImage(cache, dockerImageDetails);
    Assert.assertFalse(localImage.isPresent());

    // Config in cache, but not layers
    String configHash = "066872f17ae819f846a6d5abcfc3165abe13fb0a157640fa8cb7af81077670c0";
    Files.copy(
        getResource("core/extraction/test-cache/local/config/" + configHash),
        cachePath.resolve("local/config/" + configHash));
    localImage = LocalBaseImageSteps.getCachedDockerImage(cache, dockerImageDetails);
    Assert.assertFalse(localImage.isPresent());

    // One layer missing
    String diffId = "5e701122d3347fae0758cd5b7f0692c686fcd07b0e7fd9c4a125fbdbbedc04dd";
    String digest = "0011328ac5dfe3dde40c7c5e0e00c98d1833a3aeae2bfb668cf9eb965c229c7f";
    Files.createDirectories(cachePath.resolve("local").resolve(diffId));
    Files.copy(
        getResource("core/extraction/test-cache/local/" + diffId + "/" + digest),
        cachePath.resolve("local").resolve(diffId).resolve(digest));
    Files.write(
        cachePath.resolve("local").resolve(diffId).resolve("compression"),
        "gzip".getBytes(StandardCharsets.UTF_8));
    localImage = LocalBaseImageSteps.getCachedDockerImage(cache, dockerImageDetails);
    Assert.assertFalse(localImage.isPresent());

    // Image fully in cache
    diffId = "f1ac3015bcbf0ada4750d728626eb10f0f585199e2b667dcd79e49f0e926178e";
    digest = "c10ef24a5cef5092bbcb5a5666721cff7b86ce978c203a958d1fc86ee6c19f94";
    Files.createDirectories(cachePath.resolve("local").resolve(diffId));
    Files.copy(
        getResource("core/extraction/test-cache/local/" + diffId + "/" + digest),
        cachePath.resolve("local").resolve(diffId).resolve(digest));
    Files.write(
        cachePath.resolve("local").resolve(diffId).resolve("compression"),
        "gzip".getBytes(StandardCharsets.UTF_8));
    localImage = LocalBaseImageSteps.getCachedDockerImage(cache, dockerImageDetails);
    Assert.assertTrue(localImage.isPresent());
    LocalImage image = localImage.get();
    Assert.assertEquals(2, image.configurationTemplate.getLayerCount());
    Assert.assertEquals(2, image.layers.size());
    Assert.assertEquals(
        "application/vnd.oci.image.layer.v1.tar+gzip",
        Futures.getUnchecked(image.layers.get(0)).getMediaType());
    Assert.assertEquals(
        "application/vnd.oci.image.layer.v1.tar+gzip",
        Futures.getUnchecked(image.layers.get(1)).getMediaType());

    // Another recorded compression
    Path compressionFile = cachePath.resolve("local").resolve(diffId).resolve("compression");
    Files.write(compressionFile, "zstd".getBytes(StandardCharsets.UTF_8));
    localImage = LocalBaseImageSteps.getCachedDockerImage(cache, dockerImageDetails);
    Assert.assertTrue(localImage.isPresent());
    Assert.assertEquals(
        "application/vnd.oci.image.layer.v1.tar+gzip",
        Futures.getUnchecked(localImage.get().layers.get(0)).getMediaType());
    Assert.assertEquals(
        "application/vnd.oci.image.layer.v1.tar+zstd",
        Futures.getUnchecked(localImage.get().layers.get(1)).getMediaType());

    // No recorded compression
    Files.delete(compressionFile);
    localImage = LocalBaseImageSteps.getCachedDockerImage(cache, dockerImageDetails);
    Assert.assertFalse(localImage.isPresent());
  }

  @Test
  public void testCacheDockerImageTar_everyLayerIsSniffed() throws Exception {
    byte[] tarA = tarWithEntry("a", "layer A");
    byte[] tarB = tarWithEntry("b", "layer B");
    byte[] tarC = tarWithEntry("c", "layer C");
    byte[] gzipA = compress(CompressorStreamFactory.GZIP, tarA);
    byte[] zstdB = compress(CompressorStreamFactory.ZSTANDARD, tarB);
    Mockito.when(buildContext.getLayerCompression()).thenReturn(LayerCompression.NONE);

    LocalImage result =
        LocalBaseImageSteps.cacheDockerImageTar(
            buildContext,
            dockerTar(new byte[][] {tarA, tarB, tarC}, new byte[][] {gzipA, zstdB, tarC}),
            progressEventDispatcherFactory,
            tempDirectoryProvider);

    Assert.assertEquals(3, result.layers.size());
    PreparedLayer layerA = result.layers.get(0).get();
    PreparedLayer layerB = result.layers.get(1).get();
    PreparedLayer layerC = result.layers.get(2).get();
    Assert.assertEquals("application/vnd.oci.image.layer.v1.tar+gzip", layerA.getMediaType());
    Assert.assertEquals("application/vnd.oci.image.layer.v1.tar+zstd", layerB.getMediaType());
    Assert.assertEquals("application/vnd.oci.image.layer.v1.tar", layerC.getMediaType());
    Assert.assertEquals(digestOf(gzipA), layerA.getBlobDescriptor().getDigest());
    Assert.assertEquals(digestOf(zstdB), layerB.getBlobDescriptor().getDigest());
    Assert.assertEquals(digestOf(tarC), layerC.getBlobDescriptor().getDigest());
    Assert.assertEquals(digestOf(tarA), layerA.getDiffId());
    Assert.assertEquals(digestOf(tarB), layerB.getDiffId());
    Assert.assertEquals(digestOf(tarC), layerC.getDiffId());
  }

  @Test
  public void testCacheDockerImageTar_uncompressedLayerUsesConfiguredCompression()
      throws Exception {
    byte[] tar = tarWithEntry("a", "layer A");
    Mockito.when(buildContext.getLayerCompression()).thenReturn(LayerCompression.ZSTD);

    LocalImage result =
        LocalBaseImageSteps.cacheDockerImageTar(
            buildContext,
            dockerTar(new byte[][] {tar}, new byte[][] {tar}),
            progressEventDispatcherFactory,
            tempDirectoryProvider);

    PreparedLayer layer = result.layers.get(0).get();
    Assert.assertEquals("application/vnd.oci.image.layer.v1.tar+zstd", layer.getMediaType());
    Assert.assertEquals(digestOf(tar), layer.getDiffId());
    try (InputStream decompressed =
        new ZstdCompressorInputStream(
            new ByteArrayInputStream(Blobs.writeToByteArray(layer.getBlob())))) {
      Assert.assertArrayEquals(tar, ByteStreams.toByteArray(decompressed));
    }
  }

  @Test
  public void testCacheDockerImageTar_cachedGzipLayerIsReusedWhenConfiguredZstd() throws Exception {
    byte[] tar = tarWithEntry("a", "layer A");
    Path dockerTar = dockerTar(new byte[][] {tar}, new byte[][] {tar});

    PreparedLayer first =
        LocalBaseImageSteps.cacheDockerImageTar(
                buildContext, dockerTar, progressEventDispatcherFactory, tempDirectoryProvider)
            .layers
            .get(0)
            .get();
    Assert.assertEquals("application/vnd.oci.image.layer.v1.tar+gzip", first.getMediaType());

    Mockito.when(buildContext.getLayerCompression()).thenReturn(LayerCompression.ZSTD);
    PreparedLayer second =
        LocalBaseImageSteps.cacheDockerImageTar(
                buildContext, dockerTar, progressEventDispatcherFactory, tempDirectoryProvider)
            .layers
            .get(0)
            .get();

    Assert.assertEquals("application/vnd.oci.image.layer.v1.tar+gzip", second.getMediaType());
    Assert.assertEquals(
        first.getBlobDescriptor().getDigest(), second.getBlobDescriptor().getDigest());
    Path compressionFile =
        cacheDirectory.resolve("local").resolve(digestOf(tar).getHash()).resolve("compression");
    Assert.assertEquals(
        "gzip", new String(Files.readAllBytes(compressionFile), StandardCharsets.UTF_8));
  }

  @Test
  public void testReturnImageAndRegistryClientStep_keepsLayerMediaTypes() throws Exception {
    DescriptorDigest zstdDigest = digestOf(new byte[] {1});
    DescriptorDigest gzipDigest = digestOf(new byte[] {2});
    DescriptorDigest zstdDiffId = digestOf(new byte[] {3});
    DescriptorDigest gzipDiffId = digestOf(new byte[] {4});
    ContainerConfigurationTemplate configurationTemplate = new ContainerConfigurationTemplate();
    configurationTemplate.addLayerDiffId(zstdDiffId);
    configurationTemplate.addLayerDiffId(gzipDiffId);
    List<PreparedLayer> layers =
        ImmutableList.of(
            new PreparedLayer.Builder(
                    new ReferenceLayer(
                        new BlobDescriptor(1, zstdDigest), zstdDiffId, LayerMediaTypes.OCI_ZSTD))
                .build(),
            new PreparedLayer.Builder(
                    new ReferenceLayer(
                        new BlobDescriptor(1, gzipDigest), gzipDiffId, LayerMediaTypes.OCI_GZIP))
                .build());

    ImagesAndRegistryClient result =
        LocalBaseImageSteps.returnImageAndRegistryClientStep(layers, configurationTemplate).call();

    List<Layer> baseImageLayers = result.images.get(0).getLayers();
    Assert.assertEquals(2, baseImageLayers.size());
    Assert.assertEquals(
        "application/vnd.docker.image.rootfs.diff.tar.zstd", baseImageLayers.get(0).getMediaType());
    Assert.assertEquals(
        "application/vnd.docker.image.rootfs.diff.tar.gzip", baseImageLayers.get(1).getMediaType());
  }
}
