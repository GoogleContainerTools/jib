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
import com.google.cloud.tools.jib.api.LogEvent;
import com.google.cloud.tools.jib.api.RegistryException;
import com.google.cloud.tools.jib.blob.Blob;
import com.google.cloud.tools.jib.blob.BlobDescriptor;
import com.google.cloud.tools.jib.blob.Blobs;
import com.google.cloud.tools.jib.builder.ProgressEventDispatcher;
import com.google.cloud.tools.jib.builder.steps.PreparedLayer.StateInTarget;
import com.google.cloud.tools.jib.cache.Cache;
import com.google.cloud.tools.jib.cache.CacheCorruptedException;
import com.google.cloud.tools.jib.cache.CachedLayer;
import com.google.cloud.tools.jib.configuration.BuildContext;
import com.google.cloud.tools.jib.event.EventHandlers;
import com.google.cloud.tools.jib.hash.Digests;
import com.google.cloud.tools.jib.image.DigestOnlyLayer;
import com.google.cloud.tools.jib.image.Layer;
import com.google.cloud.tools.jib.image.LayerMediaTypes;
import com.google.cloud.tools.jib.image.ReferenceLayer;
import com.google.cloud.tools.jib.registry.RegistryClient;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.DigestException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import org.apache.commons.compress.compressors.CompressorException;
import org.apache.commons.compress.compressors.CompressorStreamFactory;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.mockito.AdditionalAnswers;
import org.mockito.Answers;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.MockitoJUnitRunner;
import org.mockito.stubbing.Answer3;

/** Tests for {@link ObtainBaseImageLayerStep}. */
@RunWith(MockitoJUnitRunner.class)
public class ObtainBaseImageLayerStepTest {

  @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

  private DescriptorDigest existingLayerDigest;
  private DescriptorDigest freshLayerDigest;

  private Layer existingLayer;
  private Layer freshLayer;
  @Mock private RegistryClient registryClient;

  @Mock(answer = Answers.RETURNS_MOCKS)
  private BuildContext buildContext;

  @Mock(answer = Answers.RETURNS_MOCKS)
  private ProgressEventDispatcher.Factory progressDispatcherFactory;

  @Before
  public void setUp() throws IOException, RegistryException, DigestException {
    existingLayerDigest =
        DescriptorDigest.fromHash(
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
    freshLayerDigest =
        DescriptorDigest.fromHash(
            "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");

    DescriptorDigest diffId = Mockito.mock(DescriptorDigest.class);
    existingLayer =
        new ReferenceLayer(
            new BlobDescriptor(existingLayerDigest), diffId, LayerMediaTypes.OCI_ZSTD);
    freshLayer =
        new ReferenceLayer(new BlobDescriptor(freshLayerDigest), diffId, LayerMediaTypes.OCI_ZSTD);

    Mockito.when(registryClient.checkBlob(existingLayerDigest))
        .thenReturn(Optional.of(Mockito.mock(BlobDescriptor.class)));
    Mockito.when(registryClient.checkBlob(freshLayerDigest)).thenReturn(Optional.empty());

    // necessary to prevent error from classes dealing with progress report
    Answer3<Blob, DescriptorDigest, Consumer<Long>, Consumer<Long>> progressSizeSetter =
        (ignored1, progressSizeConsumer, ignored2) -> {
          progressSizeConsumer.accept(Long.valueOf(12345));
          return null;
        };
    Mockito.when(registryClient.pullBlob(Mockito.any(), Mockito.any(), Mockito.any()))
        .thenAnswer(AdditionalAnswers.answer(progressSizeSetter));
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

  private void useRealBaseImageLayersCache() throws IOException, CacheDirectoryCreationException {
    Mockito.when(buildContext.getBaseImageLayersCache())
        .thenReturn(Cache.withDirectory(temporaryFolder.newFolder().toPath()));
  }

  private void pullAnswersWith(byte[] content) throws IOException {
    Answer3<Blob, DescriptorDigest, Consumer<Long>, Consumer<Long>> blobSupplier =
        (ignored1, progressSizeConsumer, ignored2) -> {
          progressSizeConsumer.accept(Long.valueOf(content.length));
          return Blobs.from(new ByteArrayInputStream(content));
        };
    Mockito.doAnswer(AdditionalAnswers.answer(blobSupplier))
        .when(registryClient)
        .pullBlob(Mockito.any(), Mockito.any(), Mockito.any());
  }

  @Test
  public void testForSelectiveDownload_existingLayer()
      throws IOException, CacheCorruptedException, RegistryException {
    ObtainBaseImageLayerStep puller =
        ObtainBaseImageLayerStep.forSelectiveDownload(
            buildContext, progressDispatcherFactory, existingLayer, registryClient, registryClient);

    PreparedLayer preparedLayer = puller.call();

    Assert.assertEquals(StateInTarget.EXISTING, preparedLayer.getStateInTarget());
    // Should have queried the blob.
    Mockito.verify(registryClient).checkBlob(existingLayerDigest);
    // The layer should not be pulled.
    Mockito.verify(registryClient, Mockito.never())
        .pullBlob(Mockito.eq(existingLayerDigest), Mockito.any(), Mockito.any());
    Mockito.verifyNoMoreInteractions(registryClient);
  }

  @Test
  public void testForSelectiveDownload_freshLayer()
      throws IOException, CacheCorruptedException, RegistryException {
    ObtainBaseImageLayerStep puller =
        ObtainBaseImageLayerStep.forSelectiveDownload(
            buildContext, progressDispatcherFactory, freshLayer, registryClient, registryClient);

    PreparedLayer preparedLayer = puller.call();

    Assert.assertEquals(StateInTarget.MISSING, preparedLayer.getStateInTarget());
    // Should have queried the blob.
    Mockito.verify(registryClient).checkBlob(freshLayerDigest);
    // The layer should not be pulled.
    Mockito.verify(registryClient)
        .pullBlob(Mockito.eq(freshLayerDigest), Mockito.any(), Mockito.any());
    Mockito.verifyNoMoreInteractions(registryClient);
  }

  @Test
  public void testForForcedDownload_existingLayer()
      throws IOException, CacheCorruptedException, RegistryException {
    ObtainBaseImageLayerStep puller =
        ObtainBaseImageLayerStep.forForcedDownload(
            buildContext, progressDispatcherFactory, existingLayer, registryClient);
    PreparedLayer preparedLayer = puller.call();

    // existence unknown
    Assert.assertEquals(StateInTarget.UNKNOWN, preparedLayer.getStateInTarget());
    // No blob checking should happen.
    Mockito.verify(registryClient, Mockito.never()).checkBlob(Mockito.any());
    // The layer should be pulled.
    Mockito.verify(registryClient)
        .pullBlob(Mockito.eq(existingLayerDigest), Mockito.any(), Mockito.any());
    Mockito.verifyNoMoreInteractions(registryClient);
  }

  @Test
  public void testForForcedDownload_freshLayer()
      throws IOException, CacheCorruptedException, RegistryException {
    Cache cache = Mockito.mock(Cache.class, Answers.RETURNS_MOCKS);
    Mockito.when(buildContext.getBaseImageLayersCache()).thenReturn(cache);
    ObtainBaseImageLayerStep puller =
        ObtainBaseImageLayerStep.forForcedDownload(
            buildContext, progressDispatcherFactory, freshLayer, registryClient);
    PreparedLayer preparedLayer = puller.call();

    // existence unknown
    Assert.assertEquals(StateInTarget.UNKNOWN, preparedLayer.getStateInTarget());
    // No blob checking should happen.
    Mockito.verify(registryClient, Mockito.never()).checkBlob(Mockito.any());
    // The layer should be pulled.
    Mockito.verify(registryClient)
        .pullBlob(Mockito.eq(freshLayerDigest), Mockito.any(), Mockito.any());
    Mockito.verifyNoMoreInteractions(registryClient);
    Mockito.verify(cache)
        .writeCompressedLayer(
            Mockito.any(),
            Mockito.eq("application/vnd.oci.image.layer.v1.tar+zstd"),
            Mockito.any());
  }

  @Test
  public void testCachedLayerGetsManifestMediaType()
      throws IOException, CacheCorruptedException, RegistryException,
          CacheDirectoryCreationException {
    Cache cache = Cache.withDirectory(temporaryFolder.newFolder().toPath());
    Mockito.when(buildContext.getBaseImageLayersCache()).thenReturn(cache);
    Blob zstdLayerBlob =
        Blobs.from(
            new ByteArrayInputStream(
                compress(CompressorStreamFactory.ZSTANDARD, new byte[] {1, 2, 3})));
    CachedLayer cachedLayer =
        cache.writeCompressedLayer(zstdLayerBlob, LayerMediaTypes.DOCKER_ZSTD, null);
    freshLayer =
        new ReferenceLayer(
            cachedLayer.getBlobDescriptor(), cachedLayer.getDiffId(), LayerMediaTypes.OCI_ZSTD);

    PreparedLayer preparedLayer =
        ObtainBaseImageLayerStep.forForcedDownload(
                buildContext, progressDispatcherFactory, freshLayer, registryClient)
            .call();

    Assert.assertEquals(
        "application/vnd.oci.image.layer.v1.tar+zstd", preparedLayer.getMediaType());
    Mockito.verify(registryClient, Mockito.never())
        .pullBlob(Mockito.any(), Mockito.any(), Mockito.any());
  }

  @Test
  public void testExistingInTargetKeepsManifestMediaType()
      throws IOException, CacheCorruptedException, RegistryException {
    PreparedLayer preparedLayer =
        ObtainBaseImageLayerStep.forSelectiveDownload(
                buildContext,
                progressDispatcherFactory,
                existingLayer,
                registryClient,
                registryClient)
            .call();

    Assert.assertEquals(
        "application/vnd.oci.image.layer.v1.tar+zstd", preparedLayer.getMediaType());
  }

  @Test
  public void testUncompressedBaseLayerGetsConfigDiffId()
      throws IOException, CacheCorruptedException, RegistryException,
          CacheDirectoryCreationException {
    useRealBaseImageLayersCache();
    byte[] content = "uncompressedLayerBlob".getBytes(StandardCharsets.UTF_8);
    DescriptorDigest digest = digestOf(content);
    pullAnswersWith(content);
    Layer layer = new ReferenceLayer(new BlobDescriptor(digest), digest, LayerMediaTypes.OCI_TAR);

    PreparedLayer preparedLayer =
        ObtainBaseImageLayerStep.forForcedDownload(
                buildContext, progressDispatcherFactory, layer, registryClient)
            .call();

    Assert.assertEquals(digest, preparedLayer.getBlobDescriptor().getDigest());
    Assert.assertEquals(digest, preparedLayer.getDiffId());
    Assert.assertEquals("application/vnd.oci.image.layer.v1.tar", preparedLayer.getMediaType());
  }

  private List<String> captureWarnings() {
    List<String> warnings = new ArrayList<>();
    Mockito.when(buildContext.getEventHandlers())
        .thenReturn(
            EventHandlers.builder()
                .add(
                    LogEvent.class,
                    logEvent -> {
                      if (logEvent.getLevel() == LogEvent.Level.WARN) {
                        warnings.add(logEvent.getMessage());
                      }
                    })
                .build());
    return warnings;
  }

  @Test
  public void testLayerDeclaredCompressedButItsOwnDiffWarns()
      throws IOException, CacheCorruptedException, RegistryException,
          CacheDirectoryCreationException {
    useRealBaseImageLayersCache();
    List<String> warnings = captureWarnings();
    byte[] content = new byte[] {1, 2, 3};
    pullAnswersWith(content);
    DescriptorDigest digest = digestOf(content);
    Layer layer =
        new ReferenceLayer(new BlobDescriptor(digest), digest, LayerMediaTypes.DOCKER_GZIP);

    PreparedLayer preparedLayer =
        ObtainBaseImageLayerStep.forForcedDownload(
                buildContext, progressDispatcherFactory, layer, registryClient)
            .call();

    Assert.assertEquals(
        "application/vnd.docker.image.rootfs.diff.tar.gzip", preparedLayer.getMediaType());
    Assert.assertEquals(
        Collections.singletonList(
            "Base image layer "
                + digest
                + " is declared as application/vnd.docker.image.rootfs.diff.tar.gzip but is not "
                + "compressed (its digest equals its diff ID); keeping the declared media type"),
        warnings);
  }

  @Test
  public void testMislabelledLayerWarnsWhenBlobExistsOnTarget()
      throws IOException, CacheCorruptedException, RegistryException {
    List<String> warnings = captureWarnings();
    Layer layer =
        new ReferenceLayer(
            new BlobDescriptor(existingLayerDigest), existingLayerDigest, LayerMediaTypes.OCI_GZIP);

    PreparedLayer preparedLayer =
        ObtainBaseImageLayerStep.forSelectiveDownload(
                buildContext, progressDispatcherFactory, layer, registryClient, registryClient)
            .call();

    Assert.assertEquals(StateInTarget.EXISTING, preparedLayer.getStateInTarget());
    Assert.assertEquals(
        Collections.singletonList(
            "Base image layer "
                + existingLayerDigest
                + " is declared as application/vnd.oci.image.layer.v1.tar+gzip but is not "
                + "compressed (its digest equals its diff ID); keeping the declared media type"),
        warnings);
  }

  @Test
  public void testLayerDeclaredUncompressedButNotItsOwnDiffWarns()
      throws IOException, CacheCorruptedException, RegistryException {
    List<String> warnings = captureWarnings();
    Layer layer =
        new ReferenceLayer(
            new BlobDescriptor(existingLayerDigest), freshLayerDigest, LayerMediaTypes.OCI_TAR);

    ObtainBaseImageLayerStep.forSelectiveDownload(
            buildContext, progressDispatcherFactory, layer, registryClient, registryClient)
        .call();

    Assert.assertEquals(
        Collections.singletonList(
            "Base image layer "
                + existingLayerDigest
                + " is declared as application/vnd.oci.image.layer.v1.tar but is not uncompressed "
                + "(its digest differs from its diff ID); keeping the declared media type"),
        warnings);
  }

  @Test
  public void testZstdLayerDeclaredAsGzipDoesNotWarn()
      throws IOException, CacheCorruptedException, RegistryException,
          CacheDirectoryCreationException {
    useRealBaseImageLayersCache();
    List<String> warnings = captureWarnings();
    byte[] content = new byte[] {1, 2, 3};
    byte[] zstdContent = compress(CompressorStreamFactory.ZSTANDARD, content);
    pullAnswersWith(zstdContent);
    Layer layer =
        new ReferenceLayer(
            new BlobDescriptor(digestOf(zstdContent)),
            digestOf(content),
            LayerMediaTypes.DOCKER_GZIP);

    PreparedLayer preparedLayer =
        ObtainBaseImageLayerStep.forForcedDownload(
                buildContext, progressDispatcherFactory, layer, registryClient)
            .call();

    Assert.assertEquals(
        "application/vnd.docker.image.rootfs.diff.tar.gzip", preparedLayer.getMediaType());
    Assert.assertEquals(Collections.emptyList(), warnings);
  }

  @Test
  public void testDigestOnlyLayerPassesNoDiffId()
      throws IOException, CacheCorruptedException, RegistryException,
          CacheDirectoryCreationException {
    useRealBaseImageLayersCache();
    byte[] content = new byte[] {1, 2, 3};
    byte[] gzipContent = compress(CompressorStreamFactory.GZIP, content);
    pullAnswersWith(gzipContent);

    PreparedLayer preparedLayer =
        ObtainBaseImageLayerStep.forForcedDownload(
                buildContext,
                progressDispatcherFactory,
                new DigestOnlyLayer(digestOf(gzipContent)),
                registryClient)
            .call();

    Assert.assertEquals(digestOf(content), preparedLayer.getDiffId());
  }

  @Test
  public void testLayerMissingInCacheInOfflineMode()
      throws CacheCorruptedException, RegistryException {
    Mockito.when(buildContext.isOffline()).thenReturn(true);

    ObtainBaseImageLayerStep puller =
        ObtainBaseImageLayerStep.forForcedDownload(
            buildContext, progressDispatcherFactory, freshLayer, registryClient);
    try {
      puller.call();
      Assert.fail();
    } catch (IOException ex) {
      Assert.assertEquals(
          "Cannot run Jib in offline mode; local Jib cache for base image is missing image layer "
              + "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb. Rerun "
              + "Jib in online mode with \"-Djib.alwaysCacheBaseImage=true\" to re-download the "
              + "base image layers.",
          ex.getMessage());
    }
  }
}
