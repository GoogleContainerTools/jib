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
import com.google.cloud.tools.jib.image.json.ManifestTemplate;
import com.google.cloud.tools.jib.image.json.OciManifestTemplate;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import java.util.Optional;

/** The media types of image layers and their relation to the layer compression. */
public final class LayerMediaTypes {

  /** The OCI media type of an uncompressed layer. */
  public static final String OCI_TAR = "application/vnd.oci.image.layer.v1.tar";

  /** The OCI media type of a gzip-compressed layer. */
  public static final String OCI_GZIP = "application/vnd.oci.image.layer.v1.tar+gzip";

  /** The OCI media type of a zstd-compressed layer. */
  public static final String OCI_ZSTD = "application/vnd.oci.image.layer.v1.tar+zstd";

  /** The Docker media type of an uncompressed layer. */
  public static final String DOCKER_TAR = "application/vnd.docker.image.rootfs.diff.tar";

  /** The Docker media type of a gzip-compressed layer. */
  public static final String DOCKER_GZIP = "application/vnd.docker.image.rootfs.diff.tar.gzip";

  /**
   * The media type containerd and BuildKit use for a zstd-compressed layer of a Docker image; the
   * Docker image manifest specification does not define one.
   */
  public static final String DOCKER_ZSTD = "application/vnd.docker.image.rootfs.diff.tar.zstd";

  private static final String OCI_NONDISTRIBUTABLE_TAR =
      "application/vnd.oci.image.layer.nondistributable.v1.tar";
  private static final String OCI_NONDISTRIBUTABLE_GZIP = OCI_NONDISTRIBUTABLE_TAR + "+gzip";
  private static final String OCI_NONDISTRIBUTABLE_ZSTD = OCI_NONDISTRIBUTABLE_TAR + "+zstd";
  private static final String DOCKER_FOREIGN =
      "application/vnd.docker.image.rootfs.foreign.diff.tar.gzip";

  private static final ImmutableMap<String, String> FOREIGN_TO_PLAIN =
      ImmutableMap.of(
          DOCKER_FOREIGN, DOCKER_GZIP,
          OCI_NONDISTRIBUTABLE_TAR, OCI_TAR,
          OCI_NONDISTRIBUTABLE_GZIP, OCI_GZIP,
          OCI_NONDISTRIBUTABLE_ZSTD, OCI_ZSTD);

  private static final ImmutableMap<String, LayerCompression> COMPRESSIONS =
      ImmutableMap.<String, LayerCompression>builder()
          .put(OCI_TAR, LayerCompression.NONE)
          .put(OCI_GZIP, LayerCompression.GZIP)
          .put(OCI_ZSTD, LayerCompression.ZSTD)
          .put(DOCKER_TAR, LayerCompression.NONE)
          .put(DOCKER_GZIP, LayerCompression.GZIP)
          .put(DOCKER_ZSTD, LayerCompression.ZSTD)
          .build();

  private static final ImmutableMap<LayerCompression, String> OCI_TYPES =
      ImmutableMap.of(
          LayerCompression.NONE, OCI_TAR,
          LayerCompression.GZIP, OCI_GZIP,
          LayerCompression.ZSTD, OCI_ZSTD);

  private static final ImmutableMap<LayerCompression, String> DOCKER_TYPES =
      ImmutableMap.of(
          LayerCompression.NONE, DOCKER_TAR,
          LayerCompression.GZIP, DOCKER_GZIP,
          LayerCompression.ZSTD, DOCKER_ZSTD);

  private static final ImmutableSet<String> OCI_STANDARD =
      ImmutableSet.of(
          OCI_TAR,
          OCI_GZIP,
          OCI_ZSTD,
          OCI_NONDISTRIBUTABLE_TAR,
          OCI_NONDISTRIBUTABLE_GZIP,
          OCI_NONDISTRIBUTABLE_ZSTD);

  private static final ImmutableSet<String> DOCKER_STANDARD =
      ImmutableSet.of(DOCKER_TAR, DOCKER_GZIP, DOCKER_ZSTD, DOCKER_FOREIGN);

  /**
   * Translates a layer media type to its equivalent in the target manifest format.
   *
   * @param mediaType the media type of the layer
   * @param format the manifest format the layer is written to; {@link OciManifestTemplate} is OCI,
   *     any other format is Docker
   * @return the equivalent media type of {@code format}, or {@code mediaType} itself if it is not a
   *     known layer media type
   */
  public static String forFormat(String mediaType, Class<? extends ManifestTemplate> format) {
    LayerCompression compression = COMPRESSIONS.get(mediaType);
    if (compression == null) {
      return mediaType;
    }
    return (isOci(format) ? OCI_TYPES : DOCKER_TYPES).getOrDefault(compression, mediaType);
  }

  /**
   * Checks whether a layer media type is an established one of the target manifest format: defined
   * by its specification or, for the uncompressed and zstd Docker types, by the tools that
   * implement it.
   *
   * @param mediaType the media type of the layer
   * @param format the manifest format the layer is written to; {@link OciManifestTemplate} is OCI,
   *     any other format is Docker
   * @return {@code true} if {@code mediaType} is an established layer media type of {@code format}
   */
  public static boolean isStandard(String mediaType, Class<? extends ManifestTemplate> format) {
    return (isOci(format) ? OCI_STANDARD : DOCKER_STANDARD).contains(mediaType);
  }

  /**
   * Gets the OCI layer media type for a compression.
   *
   * @param compression the compression of the layer
   * @return the OCI media type; for a compression other than gzip, zstd and none, the uncompressed
   *     OCI media type with the suffix {@code +<name>}
   */
  public static String forCompression(LayerCompression compression) {
    String mediaType = OCI_TYPES.get(compression);
    return mediaType == null ? OCI_TAR + "+" + compression.getName() : mediaType;
  }

  /**
   * Gets the compression a layer media type stands for.
   *
   * @param mediaType the media type of the layer
   * @return the compression, or {@link Optional#empty()} if {@code mediaType} is not a known layer
   *     media type
   */
  public static Optional<LayerCompression> getCompression(String mediaType) {
    return Optional.ofNullable(COMPRESSIONS.get(mediaType));
  }

  /**
   * Translates a foreign layer media type to the distributable media type of the same format and
   * compression.
   *
   * @param mediaType the media type of the layer
   * @return the distributable media type, or {@code mediaType} itself if it is not a foreign layer
   *     media type
   */
  public static String toPlain(String mediaType) {
    return FOREIGN_TO_PLAIN.getOrDefault(mediaType, mediaType);
  }

  private static boolean isOci(Class<? extends ManifestTemplate> format) {
    return OciManifestTemplate.class.equals(format);
  }

  private LayerMediaTypes() {}
}
