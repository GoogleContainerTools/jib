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

package com.google.cloud.tools.jib.image;

import com.google.cloud.tools.jib.api.LayerCompression;
import com.google.cloud.tools.jib.image.json.OciManifestTemplate;
import com.google.cloud.tools.jib.image.json.V21ManifestTemplate;
import com.google.cloud.tools.jib.image.json.V22ManifestTemplate;
import java.util.Optional;
import org.junit.Assert;
import org.junit.Test;

/** Tests for {@link LayerMediaTypes}. */
public class LayerMediaTypesTest {

  private static final String OCI_FOO = "application/vnd.oci.image.layer.v1.tar+foo";
  private static final String DOCKER_FOREIGN =
      "application/vnd.docker.image.rootfs.foreign.diff.tar.gzip";

  @Test
  public void testForFormat() {
    Assert.assertEquals(
        "application/vnd.oci.image.layer.v1.tar+gzip",
        LayerMediaTypes.forFormat(LayerMediaTypes.DOCKER_GZIP, OciManifestTemplate.class));
    Assert.assertEquals(
        "application/vnd.docker.image.rootfs.diff.tar.gzip",
        LayerMediaTypes.forFormat(LayerMediaTypes.OCI_GZIP, V22ManifestTemplate.class));
    Assert.assertEquals(
        "application/vnd.docker.image.rootfs.diff.tar",
        LayerMediaTypes.forFormat(LayerMediaTypes.OCI_TAR, V22ManifestTemplate.class));
    Assert.assertEquals(
        "application/vnd.docker.image.rootfs.diff.tar.zstd",
        LayerMediaTypes.forFormat(LayerMediaTypes.OCI_ZSTD, V22ManifestTemplate.class));
    Assert.assertEquals(
        "application/vnd.oci.image.layer.v1.tar+zstd",
        LayerMediaTypes.forFormat(LayerMediaTypes.DOCKER_ZSTD, OciManifestTemplate.class));
    Assert.assertEquals(
        "application/vnd.docker.image.rootfs.diff.tar.zstd",
        LayerMediaTypes.forFormat(LayerMediaTypes.DOCKER_ZSTD, V22ManifestTemplate.class));
    Assert.assertEquals(
        "application/vnd.docker.image.rootfs.diff.tar.gzip",
        LayerMediaTypes.forFormat(LayerMediaTypes.OCI_GZIP, V21ManifestTemplate.class));
  }

  @Test
  public void testForFormat_unknownAndForeignKeptVerbatim() {
    Assert.assertEquals(OCI_FOO, LayerMediaTypes.forFormat(OCI_FOO, OciManifestTemplate.class));
    Assert.assertEquals(OCI_FOO, LayerMediaTypes.forFormat(OCI_FOO, V22ManifestTemplate.class));
    Assert.assertEquals(
        DOCKER_FOREIGN, LayerMediaTypes.forFormat(DOCKER_FOREIGN, OciManifestTemplate.class));
    Assert.assertEquals(
        DOCKER_FOREIGN, LayerMediaTypes.forFormat(DOCKER_FOREIGN, V22ManifestTemplate.class));
  }

  @Test
  public void testIsStandard() {
    Assert.assertTrue(
        LayerMediaTypes.isStandard(LayerMediaTypes.OCI_ZSTD, OciManifestTemplate.class));
    Assert.assertTrue(
        LayerMediaTypes.isStandard(
            "application/vnd.oci.image.layer.nondistributable.v1.tar+gzip",
            OciManifestTemplate.class));
    Assert.assertTrue(
        LayerMediaTypes.isStandard(LayerMediaTypes.DOCKER_TAR, V22ManifestTemplate.class));
    Assert.assertTrue(LayerMediaTypes.isStandard(DOCKER_FOREIGN, V22ManifestTemplate.class));
    Assert.assertTrue(
        LayerMediaTypes.isStandard(LayerMediaTypes.DOCKER_ZSTD, V22ManifestTemplate.class));

    Assert.assertFalse(
        LayerMediaTypes.isStandard(LayerMediaTypes.DOCKER_GZIP, OciManifestTemplate.class));
    Assert.assertFalse(
        LayerMediaTypes.isStandard(LayerMediaTypes.OCI_ZSTD, V22ManifestTemplate.class));
    Assert.assertFalse(LayerMediaTypes.isStandard(OCI_FOO, OciManifestTemplate.class));
  }

  @Test
  public void testToPlain() {
    Assert.assertEquals(
        "application/vnd.docker.image.rootfs.diff.tar.gzip",
        LayerMediaTypes.toPlain(DOCKER_FOREIGN));
    Assert.assertEquals(
        "application/vnd.oci.image.layer.v1.tar",
        LayerMediaTypes.toPlain("application/vnd.oci.image.layer.nondistributable.v1.tar"));
    Assert.assertEquals(
        "application/vnd.oci.image.layer.v1.tar+gzip",
        LayerMediaTypes.toPlain("application/vnd.oci.image.layer.nondistributable.v1.tar+gzip"));
    Assert.assertEquals(
        "application/vnd.oci.image.layer.v1.tar+zstd",
        LayerMediaTypes.toPlain("application/vnd.oci.image.layer.nondistributable.v1.tar+zstd"));

    Assert.assertEquals(OCI_FOO, LayerMediaTypes.toPlain(OCI_FOO));
    Assert.assertEquals(
        "application/vnd.docker.image.rootfs.diff.tar.gzip",
        LayerMediaTypes.toPlain("application/vnd.docker.image.rootfs.diff.tar.gzip"));
  }

  @Test
  public void testForCompression_andBack() {
    Assert.assertEquals(
        "application/vnd.oci.image.layer.v1.tar+gzip",
        LayerMediaTypes.forCompression(LayerCompression.GZIP));
    Assert.assertEquals(
        "application/vnd.oci.image.layer.v1.tar+zstd",
        LayerMediaTypes.forCompression(LayerCompression.ZSTD));
    Assert.assertEquals(
        "application/vnd.oci.image.layer.v1.tar",
        LayerMediaTypes.forCompression(LayerCompression.NONE));
    Assert.assertEquals(
        "application/vnd.oci.image.layer.v1.tar+bzip2",
        LayerMediaTypes.forCompression(LayerCompression.of("bzip2")));

    Assert.assertEquals(
        Optional.of(LayerCompression.ZSTD),
        LayerMediaTypes.getCompression(LayerMediaTypes.DOCKER_ZSTD));
    Assert.assertEquals(
        Optional.of(LayerCompression.NONE),
        LayerMediaTypes.getCompression(LayerMediaTypes.DOCKER_TAR));
    Assert.assertFalse(LayerMediaTypes.getCompression(OCI_FOO).isPresent());
  }
}
