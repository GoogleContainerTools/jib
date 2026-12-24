/*
 * Copyright 2026 Google LLC.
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

package com.google.cloud.tools.jib.image.json;

import org.junit.Assert;
import org.junit.Test;

/** Tests for {@link HistoryEntry}. */
public class HistoryEntryTest {

  @Test
  public void testHasCorrespondingLayer_emptyLayer() {
    HistoryEntry historyEntry = HistoryEntry.builder().setEmptyLayer(true).build();

    Assert.assertFalse(historyEntry.hasCorrespondingLayer());
  }

  @Test
  public void testHasCorrespondingLayer_nonEmptyLayer() {
    HistoryEntry historyEntry = HistoryEntry.builder().setEmptyLayer(false).build();

    Assert.assertTrue(historyEntry.hasCorrespondingLayer());
  }

  @Test
  public void testHasCorrespondingLayer_emptyLayerUnset() {
    // Per the OCI image spec, an unset empty_layer defaults to false, so the
    // history entry corresponds to an actual layer.
    HistoryEntry historyEntry = HistoryEntry.builder().build();

    Assert.assertTrue(historyEntry.hasCorrespondingLayer());
  }
}
