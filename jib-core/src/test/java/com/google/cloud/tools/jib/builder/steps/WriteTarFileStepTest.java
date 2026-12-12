/*
 * Copyright 2024 Google LLC.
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

import com.google.cloud.tools.jib.api.ImageReference;
import com.google.cloud.tools.jib.api.InvalidImageReferenceException;
import com.google.cloud.tools.jib.api.LogEvent;
import com.google.cloud.tools.jib.blob.Blob;
import com.google.cloud.tools.jib.blob.BlobDescriptor;
import com.google.cloud.tools.jib.blob.Blobs;
import com.google.cloud.tools.jib.builder.ProgressEventDispatcher;
import com.google.cloud.tools.jib.cache.CachedLayer;
import com.google.cloud.tools.jib.configuration.BuildContext;
import com.google.cloud.tools.jib.configuration.ImageConfiguration;
import com.google.cloud.tools.jib.event.EventHandlers;
import com.google.cloud.tools.jib.image.Image;
import com.google.cloud.tools.jib.image.Layer;
import com.google.cloud.tools.jib.image.LayerMediaTypes;
import com.google.cloud.tools.jib.image.json.BuildableManifestTemplate;
import com.google.cloud.tools.jib.image.json.OciManifestTemplate;
import com.google.cloud.tools.jib.image.json.V22ManifestTemplate;
import com.google.common.collect.ImmutableSet;
import com.google.common.io.ByteStreams;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.MockitoJUnitRunner;

/** Tests for {@link WriteTarFileStep}. */
@RunWith(MockitoJUnitRunner.class)
public class WriteTarFileStepTest {

  @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

  @Mock private ProgressEventDispatcher.Factory progressDispatcherFactory;
  @Mock private BuildContext buildContext;
  @Mock private EventHandlers eventHandlers;

  private Path outputPath;

  @Before
  public void setUp() throws InvalidImageReferenceException {
    Mockito.when(buildContext.getEventHandlers()).thenReturn(eventHandlers);
    Mockito.when(buildContext.getTargetImageConfiguration())
        .thenReturn(
            ImageConfiguration.builder(ImageReference.parse("gcr.io/distroless/java:latest"))
                .build());
    Mockito.when(buildContext.getAllTargetImageTags()).thenReturn(ImmutableSet.of("latest"));

    outputPath = temporaryFolder.getRoot().toPath().resolve("image.tar");
  }

  @Test
  public void testCall_ociTarWarnsForNonStandardType() throws IOException {
    callStep(OciManifestTemplate.class, "application/vnd.oci.image.layer.v1.tar+bzip2");

    Assert.assertTrue(Files.size(outputPath) > 0);
    Mockito.verify(eventHandlers)
        .dispatch(
            LogEvent.warn(
                "Layer media type 'application/vnd.oci.image.layer.v1.tar+bzip2' is not a "
                    + "standard OCI layer type; registries and runtimes may not accept it."));
  }

  @Test
  public void testCall_dockerTarDoesNotWarn() throws IOException {
    callStep(V22ManifestTemplate.class, LayerMediaTypes.OCI_ZSTD);

    Assert.assertTrue(Files.size(outputPath) > 0);
    Mockito.verify(eventHandlers, Mockito.never())
        .dispatch(
            Mockito.argThat(
                event ->
                    event instanceof LogEvent
                        && ((LogEvent) event).getLevel() == LogEvent.Level.WARN));
  }

  private void callStep(Class<? extends BuildableManifestTemplate> format, String layerMediaType)
      throws IOException {
    Mockito.doReturn(format).when(buildContext).getTargetFormat();
    Image image = Image.builder(format).addLayer(newLayer(layerMediaType)).build();

    new WriteTarFileStep(buildContext, progressDispatcherFactory, outputPath, image).call();
  }

  private Layer newLayer(String mediaType) throws IOException {
    Path layerFile = temporaryFolder.newFile().toPath();
    Files.write(layerFile, "layer content".getBytes(StandardCharsets.UTF_8));
    Blob blob = Blobs.from(layerFile);
    BlobDescriptor blobDescriptor = blob.writeTo(ByteStreams.nullOutputStream());

    return CachedLayer.builder()
        .setLayerDigest(blobDescriptor.getDigest())
        .setLayerDiffId(blobDescriptor.getDigest())
        .setLayerSize(blobDescriptor.getSize())
        .setLayerBlob(blob)
        .setLayerMediaType(mediaType)
        .build();
  }
}
