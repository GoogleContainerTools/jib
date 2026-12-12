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

package com.google.cloud.tools.jib.api;

import java.util.Locale;

/** The compression of an image layer, identified by its lower-case name. */
public final class LayerCompression {

  /** Gzip compression. */
  public static final LayerCompression GZIP = new LayerCompression("gzip");

  /** Zstandard compression. */
  public static final LayerCompression ZSTD = new LayerCompression("zstd");

  /** No compression. */
  public static final LayerCompression NONE = new LayerCompression("none");

  /**
   * Gets the {@link LayerCompression} with the given name. Any non-empty name is accepted; the name
   * is converted to lower case.
   *
   * @param name the name of the compression, for example {@code gzip}
   * @return the {@link LayerCompression} with the lower-case {@code name}
   * @throws IllegalArgumentException if {@code name} is empty
   */
  public static LayerCompression of(String name) {
    if (name.isEmpty()) {
      throw new IllegalArgumentException("Layer compression name must not be empty");
    }
    return new LayerCompression(name.toLowerCase(Locale.ROOT));
  }

  private final String name;

  private LayerCompression(String name) {
    this.name = name;
  }

  /**
   * Gets the name of the compression.
   *
   * @return the lower-case name
   */
  public String getName() {
    return name;
  }

  @Override
  public boolean equals(Object other) {
    if (this == other) {
      return true;
    }
    if (!(other instanceof LayerCompression)) {
      return false;
    }
    return name.equals(((LayerCompression) other).name);
  }

  @Override
  public int hashCode() {
    return name.hashCode();
  }

  @Override
  public String toString() {
    return name;
  }
}
