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

import com.google.cloud.tools.jib.api.LogEvent;
import com.google.cloud.tools.jib.event.EventHandlers;
import com.google.cloud.tools.jib.image.Image;
import com.google.cloud.tools.jib.image.Layer;
import com.google.cloud.tools.jib.image.LayerMediaTypes;
import com.google.cloud.tools.jib.image.json.BuildableManifestTemplate;
import com.google.cloud.tools.jib.image.json.OciManifestTemplate;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;

/** Warns about layer media types that the manifest format being written does not define. */
class LayerMediaTypeWarner {

  /**
   * Logs one warning for every distinct layer media type that is not standard for the manifest
   * format.
   *
   * @param eventHandlers the handlers the warnings are dispatched to
   * @param format the format of the manifests being written
   * @param images the images the manifests are written for
   */
  static void warnNonStandard(
      EventHandlers eventHandlers,
      Class<? extends BuildableManifestTemplate> format,
      Collection<Image> images) {
    Set<String> nonStandardTypes = new LinkedHashSet<>();
    for (Image image : images) {
      for (Layer layer : image.getLayers()) {
        String mediaType = LayerMediaTypes.forFormat(layer.getMediaType(), format);
        if (!LayerMediaTypes.isStandard(mediaType, format)) {
          nonStandardTypes.add(mediaType);
        }
      }
    }

    String formatName = OciManifestTemplate.class.equals(format) ? "OCI" : "Docker";
    for (String mediaType : nonStandardTypes) {
      eventHandlers.dispatch(
          LogEvent.warn(
              "Layer media type '"
                  + mediaType
                  + "' is not a standard "
                  + formatName
                  + " layer type; registries and runtimes may not accept it."));
    }
  }

  private LayerMediaTypeWarner() {}
}
