/*
 * Copyright 2018 Google LLC.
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

package com.google.cloud.tools.jib.filesystem;

import com.google.common.base.Verify;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/** Static methods for operating on the filesystem. */
public class FileOperations {

  private static final ImmutableSet<PosixFilePermission> OWNER_ONLY_PERMISSIONS =
      ImmutableSet.of(
          PosixFilePermission.OWNER_READ,
          PosixFilePermission.OWNER_WRITE,
          PosixFilePermission.OWNER_EXECUTE);

  private static final FileAttribute<Set<PosixFilePermission>> OWNER_ONLY_DIRECTORY_ATTRIBUTE =
      PosixFilePermissions.asFileAttribute(OWNER_ONLY_PERMISSIONS);

  /**
   * Creates {@code directory} for use by the current user only. Missing directories, including
   * parents, are created with owner-only ({@code 0700}) permissions on POSIX filesystems. If {@code
   * directory} already exists, its permissions are reset to {@code 0700}. Existing parent
   * directories are not modified, and no permissions are applied on non-POSIX filesystems.
   *
   * <p>Rejects symbolic links at {@code directory}. Ownership of an existing directory is not
   * verified; callers must pass a path whose parent is not writable by other users.
   *
   * @param directory the directory to create
   * @return {@code directory}
   * @throws IOException if creating or securing the directory fails, or if {@code directory} is a
   *     symbolic link
   */
  public static Path createOwnerOnlyDirectories(Path directory) throws IOException {
    if (Files.isSymbolicLink(directory)) {
      throw new IOException("Directory must not be a symbolic link: " + directory);
    }
    boolean supportsPosix =
        directory.getFileSystem().supportedFileAttributeViews().contains("posix");
    if (supportsPosix) {
      Files.createDirectories(directory, OWNER_ONLY_DIRECTORY_ATTRIBUTE);
    } else {
      Files.createDirectories(directory);
    }
    // Re-check without following symlinks in case a symlink appeared after the initial check,
    // since Files.createDirectories and setPosixFilePermissions follow symlinks.
    if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
      throw new IOException("Path is not a directory: " + directory);
    }
    if (supportsPosix) {
      Files.setPosixFilePermissions(directory, OWNER_ONLY_PERMISSIONS);
    }
    return directory;
  }

  /**
   * Copies {@code sourceFiles} to the {@code destDir} directory.
   *
   * @param sourceFiles the list of source files.
   * @param destDir the directory to copy the files to.
   * @throws IOException if the copy fails.
   */
  public static void copy(ImmutableList<Path> sourceFiles, Path destDir) throws IOException {
    for (Path sourceFile : sourceFiles) {
      PathConsumer copyPathConsumer =
          path -> {
            // Creates the same path in the destDir.
            Path parent = Verify.verifyNotNull(sourceFile.getParent());
            Path destPath = destDir.resolve(parent.relativize(path));
            if (Files.isDirectory(path)) {
              Files.createDirectories(destPath);
            } else {
              Files.copy(path, destPath);
            }
          };

      if (Files.isDirectory(sourceFile)) {
        new DirectoryWalker(sourceFile).walk(copyPathConsumer);
      } else {
        copyPathConsumer.accept(sourceFile);
      }
    }
  }

  private FileOperations() {}
}
