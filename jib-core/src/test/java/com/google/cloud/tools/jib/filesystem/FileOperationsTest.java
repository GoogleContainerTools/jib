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

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.io.Resources;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Tests for {@link FileOperations}. */
public class FileOperationsTest {

  @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

  @Test
  public void testCopy() throws IOException, URISyntaxException {
    Path destDir = temporaryFolder.newFolder().toPath();
    Path libraryA =
        Paths.get(Resources.getResource("core/application/dependencies/libraryA.jar").toURI());
    Path libraryB =
        Paths.get(Resources.getResource("core/application/dependencies/libraryB.jar").toURI());
    Path dirLayer = Paths.get(Resources.getResource("core/layer").toURI());

    FileOperations.copy(ImmutableList.of(libraryA, libraryB, dirLayer), destDir);

    assertFilesEqual(libraryA, destDir.resolve("libraryA.jar"));
    assertFilesEqual(libraryB, destDir.resolve("libraryB.jar"));
    Assert.assertTrue(Files.exists(destDir.resolve("layer").resolve("a").resolve("b")));
    Assert.assertTrue(Files.exists(destDir.resolve("layer").resolve("c")));
    assertFilesEqual(
        dirLayer.resolve("a").resolve("b").resolve("bar"),
        destDir.resolve("layer").resolve("a").resolve("b").resolve("bar"));
    assertFilesEqual(
        dirLayer.resolve("c").resolve("cat"), destDir.resolve("layer").resolve("c").resolve("cat"));
    assertFilesEqual(dirLayer.resolve("foo"), destDir.resolve("layer").resolve("foo"));
  }

  @Test
  public void testCreateOwnerOnlyDirectories_setsOwnerOnlyPermissionsOnPosix() throws IOException {
    Path parent = temporaryFolder.getRoot().toPath().resolve("parent");
    Path target = parent.resolve("child");
    Assume.assumeTrue(target.getFileSystem().supportedFileAttributeViews().contains("posix"));

    Path created = FileOperations.createOwnerOnlyDirectories(target);

    Assert.assertEquals(target, created);
    Assert.assertTrue(Files.isDirectory(target));
    Assert.assertEquals(
        PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(parent));
    Assert.assertEquals(
        PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(target));
  }

  @Test
  public void testCreateOwnerOnlyDirectories_tightensExistingPermissionsOnPosix()
      throws IOException {
    Path target = temporaryFolder.newFolder("existing").toPath();
    Assume.assumeTrue(target.getFileSystem().supportedFileAttributeViews().contains("posix"));
    Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rwxrwxrwx"));

    FileOperations.createOwnerOnlyDirectories(target);

    Assert.assertEquals(
        PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(target));
  }

  @Test
  public void testCreateOwnerOnlyDirectories_rejectsSymbolicLink() throws IOException {
    Path realDir = temporaryFolder.newFolder("real").toPath();
    // Gate on POSIX because unprivileged symlink creation is not guaranteed on Windows.
    Assume.assumeTrue(realDir.getFileSystem().supportedFileAttributeViews().contains("posix"));
    Path symlink = temporaryFolder.getRoot().toPath().resolve("link");
    Files.createSymbolicLink(symlink, realDir);

    IOException exception =
        Assert.assertThrows(
            IOException.class, () -> FileOperations.createOwnerOnlyDirectories(symlink));
    Assert.assertNotNull(exception.getMessage());
    Assert.assertTrue(exception.getMessage(), exception.getMessage().contains("symbolic link"));
  }

  @Test
  public void testCreateOwnerOnlyDirectories_createsDirectoriesOnNonPosixFileSystem()
      throws IOException {
    try (FileSystem nonPosixFs = newNonPosixFileSystem()) {
      Assert.assertFalse(nonPosixFs.supportedFileAttributeViews().contains("posix"));
      Path target = nonPosixFs.getPath("/parent/child");

      Path created = FileOperations.createOwnerOnlyDirectories(target);

      Assert.assertEquals(target, created);
      Assert.assertTrue(Files.isDirectory(target));
    }
  }

  private FileSystem newNonPosixFileSystem() throws IOException {
    Path backingArchive = temporaryFolder.getRoot().toPath().resolve("non-posix-fs.zip");
    URI fsUri = URI.create("jar:" + backingArchive.toUri());
    return FileSystems.newFileSystem(fsUri, ImmutableMap.of("create", "true"));
  }

  private void assertFilesEqual(Path file1, Path file2) throws IOException {
    Assert.assertArrayEquals(Files.readAllBytes(file1), Files.readAllBytes(file2));
  }
}
