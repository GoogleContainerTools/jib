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

package com.google.cloud.tools.jib.cache;

import com.google.cloud.tools.jib.api.LayerCompression;
import com.google.common.io.ByteStreams;
import com.google.common.io.Resources;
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
import java.util.Optional;
import java.util.zip.GZIPOutputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream;
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream;
import org.hamcrest.CoreMatchers;
import org.hamcrest.MatcherAssert;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Tests for {@link LayerCompressions}. */
public class LayerCompressionsTest {

  private static Path getResource(String resource) throws URISyntaxException {
    return Paths.get(Resources.getResource(resource).toURI());
  }

  @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

  @Test
  public void testDetect() throws IOException, URISyntaxException {
    Assert.assertEquals(
        Optional.of(LayerCompression.GZIP),
        LayerCompressions.detect(getResource("core/extraction/compressed.tar.gz")));
    Assert.assertEquals(
        Optional.empty(),
        LayerCompressions.detect(getResource("core/extraction/not-compressed.tar")));
    Assert.assertEquals(
        Optional.of(LayerCompression.ZSTD),
        LayerCompressions.detect(write(compress(LayerCompression.ZSTD, "layer"))));
    Assert.assertEquals(
        Optional.of(LayerCompression.of("bzip2")), LayerCompressions.detect(write(bzip2("layer"))));
  }

  @Test
  public void testDetect_shortAndLookalikeFiles() throws IOException {
    Assert.assertEquals(Optional.empty(), LayerCompressions.detect(write(new byte[0])));
    Assert.assertEquals(Optional.empty(), LayerCompressions.detect(write(new byte[] {0x1f})));
    Assert.assertEquals(
        Optional.empty(), LayerCompressions.detect(write(tarWithEntry("BZh91AY", "content"))));
  }

  @Test
  public void testCompress_gzipIsByteIdenticalToGzipOutputStream() throws IOException {
    ByteArrayOutputStream expected = new ByteArrayOutputStream();
    try (OutputStream out = new GZIPOutputStream(expected)) {
      out.write("layer".getBytes(StandardCharsets.UTF_8));
    }

    Assert.assertArrayEquals(expected.toByteArray(), compress(LayerCompression.GZIP, "layer"));
  }

  @Test
  public void testCompress_zstdAndNone() throws IOException {
    try (InputStream in =
        new ZstdCompressorInputStream(
            new ByteArrayInputStream(compress(LayerCompression.ZSTD, "layer")))) {
      Assert.assertEquals("layer", new String(ByteStreams.toByteArray(in), StandardCharsets.UTF_8));
    }

    Assert.assertArrayEquals(
        "layer".getBytes(StandardCharsets.UTF_8), compress(LayerCompression.NONE, "layer"));

    Assert.assertThrows(
        IllegalArgumentException.class,
        () -> LayerCompressions.compress(LayerCompression.of("lz4"), new ByteArrayOutputStream()));
  }

  @Test
  public void testCompress_flushAfterClose() throws IOException {
    for (LayerCompression compression :
        new LayerCompression[] {LayerCompression.GZIP, LayerCompression.ZSTD}) {
      OutputStream out = LayerCompressions.compress(compression, new ByteArrayOutputStream());
      out.write("layer".getBytes(StandardCharsets.UTF_8));
      out.close();
      out.flush();
      out.close();
    }
  }

  @Test
  public void testDecompress_zstdUnavailable() throws IOException {
    Path file = write(compress(LayerCompression.ZSTD, "layer"));

    Assert.assertFalse(
        LayerCompressions.decompress(file, LayerCompression.ZSTD, () -> false).isPresent());

    Optional<InputStream> decompressed =
        LayerCompressions.decompress(file, LayerCompression.ZSTD, () -> true);
    Assert.assertTrue(decompressed.isPresent());
    try (InputStream in = decompressed.get()) {
      Assert.assertEquals("layer", new String(ByteStreams.toByteArray(in), StandardCharsets.UTF_8));
    }
  }

  @Test
  public void testDecompress_corruptHeaderThrows() throws IOException {
    Path file = write(new byte[] {0x1f, (byte) 0x8b, 0, 0, 0, 0, 0, 0, 0, 0});

    Assert.assertThrows(
        IOException.class,
        () -> LayerCompressions.decompress(file, LayerCompression.GZIP, () -> true));
  }

  @Test
  public void testDecompress_unknownCompressionIsEmpty() throws IOException {
    Path file = write(compress(LayerCompression.GZIP, "layer"));

    Assert.assertFalse(
        LayerCompressions.decompress(file, LayerCompression.of("foo"), () -> true).isPresent());
  }

  @Test
  public void testCheckSupported() {
    LayerCompressions.checkSupported(LayerCompression.GZIP, () -> false);
    LayerCompressions.checkSupported(LayerCompression.NONE, () -> false);
    LayerCompressions.checkSupported(LayerCompression.of("ZSTD"), () -> true);

    IllegalArgumentException unknown =
        Assert.assertThrows(
            IllegalArgumentException.class,
            () -> LayerCompressions.checkSupported(LayerCompression.of("lz4"), () -> true));
    Assert.assertEquals(
        "Unsupported layer compression 'lz4'; supported values are gzip, zstd, none",
        unknown.getMessage());

    IllegalArgumentException zstdUnavailable =
        Assert.assertThrows(
            IllegalArgumentException.class,
            () -> LayerCompressions.checkSupported(LayerCompression.ZSTD, () -> false));
    MatcherAssert.assertThat(
        zstdUnavailable.getMessage(), CoreMatchers.containsString("com.github.luben:zstd-jni"));
    MatcherAssert.assertThat(
        zstdUnavailable.getMessage(),
        CoreMatchers.containsString("docs/faq.md#i-am-seeing-noclassdeffounderror"));
  }

  private Path write(byte[] content) throws IOException {
    return Files.write(temporaryFolder.newFile().toPath(), content);
  }

  private byte[] compress(LayerCompression compression, String content) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (OutputStream out = LayerCompressions.compress(compression, bytes)) {
      out.write(content.getBytes(StandardCharsets.UTF_8));
    }
    return bytes.toByteArray();
  }

  private byte[] bzip2(String content) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (OutputStream out = new BZip2CompressorOutputStream(bytes)) {
      out.write(content.getBytes(StandardCharsets.UTF_8));
    }
    return bytes.toByteArray();
  }

  private byte[] tarWithEntry(String name, String content) throws IOException {
    byte[] contentBytes = content.getBytes(StandardCharsets.UTF_8);
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (TarArchiveOutputStream out = new TarArchiveOutputStream(bytes)) {
      TarArchiveEntry entry = new TarArchiveEntry(name);
      entry.setSize(contentBytes.length);
      out.putArchiveEntry(entry);
      out.write(contentBytes);
      out.closeArchiveEntry();
    }
    return bytes.toByteArray();
  }
}
