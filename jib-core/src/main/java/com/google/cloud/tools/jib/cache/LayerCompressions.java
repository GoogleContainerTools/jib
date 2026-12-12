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
import java.io.BufferedInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.zip.GZIPOutputStream;
import org.apache.commons.compress.compressors.CompressorException;
import org.apache.commons.compress.compressors.CompressorStreamFactory;
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorOutputStream;
import org.apache.commons.compress.compressors.zstandard.ZstdUtils;

/** Compresses layers and detects the compression of layer files. */
public final class LayerCompressions {

  private static final int ZSTD_LEVEL = 3;

  private static final int TAR_MAGIC_OFFSET = 257;
  private static final byte[] TAR_MAGIC = "ustar".getBytes(StandardCharsets.US_ASCII);

  /** Ignores {@code flush()} after {@code close()}, which zstd-jni rejects. */
  private static final class FlushAfterCloseOutputStream extends FilterOutputStream {

    private boolean closed;

    private FlushAfterCloseOutputStream(OutputStream out) {
      super(out);
    }

    @Override
    public void write(byte[] bytes, int offset, int length) throws IOException {
      out.write(bytes, offset, length);
    }

    @Override
    public void flush() throws IOException {
      if (!closed) {
        out.flush();
      }
    }

    @Override
    public void close() throws IOException {
      if (!closed) {
        closed = true;
        out.close();
      }
    }
  }

  /**
   * Checks whether zstd compression is available.
   *
   * @return {@code true} if {@code com.github.luben:zstd-jni} is on the classpath
   */
  public static boolean isZstdAvailable() {
    return ZstdUtils.isZstdCompressionAvailable();
  }

  /**
   * Checks that Jib can compress layers with {@code compression}.
   *
   * @param compression the compression to check
   * @param zstdAvailable tells whether zstd compression is available
   * @throws IllegalArgumentException if Jib cannot compress layers with {@code compression}
   */
  public static void checkSupported(LayerCompression compression, BooleanSupplier zstdAvailable) {
    if (LayerCompression.GZIP.equals(compression) || LayerCompression.NONE.equals(compression)) {
      return;
    }
    if (!LayerCompression.ZSTD.equals(compression)) {
      throw new IllegalArgumentException(
          "Unsupported layer compression '"
              + compression.getName()
              + "'; supported values are gzip, zstd, none");
    }
    if (!zstdAvailable.getAsBoolean()) {
      throw new IllegalArgumentException(
          "Layer compression 'zstd' requires com.github.luben:zstd-jni on the classpath; add it to "
              + "the Jib plugin classpath or to your application's dependencies (see "
              + "https://github.com/GoogleContainerTools/jib/blob/master/docs/faq.md"
              + "#i-am-seeing-noclassdeffounderror-comgithublubenzstdzstdoutputstream-when-building)");
    }
  }

  /**
   * Wraps {@code out} in a stream that compresses with {@code compression}.
   *
   * @param compression the compression to apply
   * @param out the stream to write the compressed bytes to
   * @return the compressing stream; {@code out} itself for {@link LayerCompression#NONE}
   * @throws IOException if an I/O exception occurs
   * @throws IllegalArgumentException if Jib cannot compress with {@code compression}
   */
  public static OutputStream compress(LayerCompression compression, OutputStream out)
      throws IOException {
    if (LayerCompression.GZIP.equals(compression)) {
      return new GZIPOutputStream(out);
    }
    if (LayerCompression.ZSTD.equals(compression)) {
      return new FlushAfterCloseOutputStream(new ZstdCompressorOutputStream(out, ZSTD_LEVEL));
    }
    if (LayerCompression.NONE.equals(compression)) {
      return out;
    }
    throw new IllegalArgumentException(
        "Unsupported layer compression '" + compression.getName() + "'");
  }

  /**
   * Detects the compression of {@code file} from its content.
   *
   * @param file the file to inspect
   * @return the detected compression, or {@link Optional#empty()} if no compression is recognized
   * @throws IOException if an I/O exception occurs
   */
  public static Optional<LayerCompression> detect(Path file) throws IOException {
    try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
      byte[] header = new byte[TAR_MAGIC_OFFSET + TAR_MAGIC.length];
      in.mark(header.length);
      int length = ByteStreams.read(in, header, 0, header.length);
      // The first entry name of an uncompressed tar can look like a compression signature.
      if (length == header.length && hasTarMagic(header)) {
        return Optional.empty();
      }
      in.reset();

      String name;
      try {
        name = CompressorStreamFactory.detect(in);
      } catch (CompressorException ex) {
        return Optional.empty();
      }
      return Optional.of(
          CompressorStreamFactory.GZIP.equals(name)
              ? LayerCompression.GZIP
              : LayerCompression.of(name));
    }
  }

  /**
   * Opens {@code file} for reading its decompressed content.
   *
   * @param file the compressed file
   * @param detected the compression of {@code file}
   * @param zstdAvailable tells whether zstd decompression is available
   * @return the decompressing stream, or {@link Optional#empty()} if no decoder is available for
   *     {@code detected}
   * @throws IOException if an I/O exception occurs, including when the decoder rejects the content
   *     of {@code file}
   */
  static Optional<InputStream> decompress(
      Path file, LayerCompression detected, BooleanSupplier zstdAvailable) throws IOException {
    if (LayerCompression.ZSTD.equals(detected) && !zstdAvailable.getAsBoolean()) {
      return Optional.empty();
    }
    String name =
        LayerCompression.GZIP.equals(detected) ? CompressorStreamFactory.GZIP : detected.getName();
    InputStream in = new BufferedInputStream(Files.newInputStream(file));
    boolean opened = false;
    try {
      InputStream decompressed =
          new CompressorStreamFactory(true).createCompressorInputStream(name, in);
      opened = true;
      return Optional.of(decompressed);
    } catch (CompressorException ex) {
      // The factory wraps a decoder's rejection of the content in a CompressorException.
      if (ex.getCause() instanceof IOException) {
        throw (IOException) ex.getCause();
      }
      return Optional.empty();
    } finally {
      if (!opened) {
        in.close();
      }
    }
  }

  private static boolean hasTarMagic(byte[] header) {
    for (int index = 0; index < TAR_MAGIC.length; index++) {
      if (header[TAR_MAGIC_OFFSET + index] != TAR_MAGIC[index]) {
        return false;
      }
    }
    return true;
  }

  private LayerCompressions() {}
}
