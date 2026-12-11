/*
 * Copyright 2020 Google LLC.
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

package com.google.cloud.tools.jib.cli;

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth8.assertThat;

import com.google.cloud.tools.jib.api.Containerizer;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import javax.annotation.Nullable;
import org.junit.After;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import picocli.CommandLine;

public class CacheDirectoriesTest {

  @Rule public TemporaryFolder temporaryFolder = new TemporaryFolder();
  @Nullable private Path createdDefaultProjectCache;

  @After
  public void tearDown() throws IOException {
    if (createdDefaultProjectCache != null) {
      Files.deleteIfExists(createdDefaultProjectCache);
    }
  }

  @Test
  public void testCacheDirectories_defaults() throws IOException {
    CommonCliOptions commonCliOptions =
        CommandLine.populateCommand(new CommonCliOptions(), "-t", "ignored");
    Path buildContext = temporaryFolder.newFolder("some-context").toPath();
    CacheDirectories cacheDirectories = CacheDirectories.from(commonCliOptions, buildContext);
    createdDefaultProjectCache = cacheDirectories.getProjectCache();

    Path expectedProjectCache =
        Containerizer.DEFAULT_BASE_CACHE_DIRECTORY
            .resolve("jib-cli-cache")
            .resolve("projects")
            .resolve(CacheDirectories.getProjectCacheDirectoryFromProject(buildContext));
    assertThat(cacheDirectories.getBaseImageCache()).isEmpty();
    assertThat(cacheDirectories.getProjectCache()).isEqualTo(expectedProjectCache);
    assertThat(cacheDirectories.getApplicationLayersCache())
        .isEqualTo(expectedProjectCache.resolve("application-layers"));
    assertThat(cacheDirectories.getExplodedArtifactDirectory())
        .isEqualTo(expectedProjectCache.resolve("exploded-artifact"));
  }

  @Test
  public void testCacheDirectories_defaultsCreateOwnerOnlyDirectories() throws IOException {
    CommonCliOptions commonCliOptions =
        CommandLine.populateCommand(new CommonCliOptions(), "-t", "ignored");
    Path buildContext = temporaryFolder.newFolder("some-context").toPath();
    Path cacheHome = temporaryFolder.newFolder("cache-home").toPath();
    Assume.assumeTrue(cacheHome.getFileSystem().supportedFileAttributeViews().contains("posix"));

    CacheDirectories cacheDirectories =
        CacheDirectories.from(commonCliOptions, buildContext, cacheHome);

    Path projectCache = cacheDirectories.getProjectCache();
    Path cliCacheRoot = cacheHome.resolve("jib-cli-cache");
    Path projectsDir = cliCacheRoot.resolve("projects");
    assertThat(projectCache)
        .isEqualTo(
            projectsDir.resolve(
                CacheDirectories.getProjectCacheDirectoryFromProject(buildContext)));
    assertThat(Files.getPosixFilePermissions(cliCacheRoot))
        .isEqualTo(PosixFilePermissions.fromString("rwx------"));
    assertThat(Files.getPosixFilePermissions(projectsDir))
        .isEqualTo(PosixFilePermissions.fromString("rwx------"));
    assertThat(Files.getPosixFilePermissions(projectCache))
        .isEqualTo(PosixFilePermissions.fromString("rwx------"));
  }

  @Test
  public void testCacheDirectories_defaultsTightenExistingPermissiveDirectories()
      throws IOException {
    CommonCliOptions commonCliOptions =
        CommandLine.populateCommand(new CommonCliOptions(), "-t", "ignored");
    Path buildContext = temporaryFolder.newFolder("some-context").toPath();
    Path cacheHome = temporaryFolder.newFolder("cache-home").toPath();
    Assume.assumeTrue(cacheHome.getFileSystem().supportedFileAttributeViews().contains("posix"));
    Path cliCacheRoot = cacheHome.resolve("jib-cli-cache");
    Path projectsDir = cliCacheRoot.resolve("projects");
    Path existingProjectCache =
        projectsDir.resolve(CacheDirectories.getProjectCacheDirectoryFromProject(buildContext));
    Files.createDirectories(existingProjectCache);
    Files.setPosixFilePermissions(cliCacheRoot, PosixFilePermissions.fromString("rwxrwxrwx"));
    Files.setPosixFilePermissions(projectsDir, PosixFilePermissions.fromString("rwxrwxrwx"));
    Files.setPosixFilePermissions(
        existingProjectCache, PosixFilePermissions.fromString("rwxrwxrwx"));

    CacheDirectories cacheDirectories =
        CacheDirectories.from(commonCliOptions, buildContext, cacheHome);

    assertThat(cacheDirectories.getProjectCache()).isEqualTo(existingProjectCache);
    assertThat(Files.getPosixFilePermissions(cliCacheRoot))
        .isEqualTo(PosixFilePermissions.fromString("rwx------"));
    assertThat(Files.getPosixFilePermissions(projectsDir))
        .isEqualTo(PosixFilePermissions.fromString("rwx------"));
    assertThat(Files.getPosixFilePermissions(existingProjectCache))
        .isEqualTo(PosixFilePermissions.fromString("rwx------"));
  }

  @Test
  public void testCacheDirectories_defaultsRejectSymlinkedCliCacheRoot() throws IOException {
    CommonCliOptions commonCliOptions =
        CommandLine.populateCommand(new CommonCliOptions(), "-t", "ignored");
    Path buildContext = temporaryFolder.newFolder("some-context").toPath();
    Path cacheHome = temporaryFolder.newFolder("cache-home").toPath();
    // Gate on POSIX because unprivileged symlink creation is not guaranteed on Windows.
    Assume.assumeTrue(cacheHome.getFileSystem().supportedFileAttributeViews().contains("posix"));
    Path elsewhere = temporaryFolder.newFolder("elsewhere").toPath();
    Files.createSymbolicLink(cacheHome.resolve("jib-cli-cache"), elsewhere);

    IOException exception =
        Assert.assertThrows(
            IOException.class,
            () -> CacheDirectories.from(commonCliOptions, buildContext, cacheHome));

    assertThat(exception).hasMessageThat().contains("--project-cache");
    assertThat(exception).hasCauseThat().hasMessageThat().contains("symbolic link");
    assertThat(elsewhere.toFile().list()).isEmpty();
  }

  @Test
  public void testCacheDirectories_configuredProjectCacheDoesNotCreateDefaultDirectory()
      throws IOException {
    CommonCliOptions commonCliOptions =
        CommandLine.populateCommand(
            new CommonCliOptions(), "-t=ignored", "--project-cache=test-project-cache");
    Path buildContext = temporaryFolder.newFolder("some-context").toPath();
    Path cacheHome = temporaryFolder.newFolder("cache-home").toPath();

    CacheDirectories cacheDirectories =
        CacheDirectories.from(commonCliOptions, buildContext, cacheHome);

    assertThat(cacheDirectories.getProjectCache()).isEqualTo(Paths.get("test-project-cache"));
    assertThat(Files.exists(cacheHome.resolve("jib-cli-cache"))).isFalse();
  }

  @Test
  public void testCacheDirectories_configuredValuesIgnoresBuildContext() throws IOException {
    CommonCliOptions commonCliOptions =
        CommandLine.populateCommand(
            new CommonCliOptions(),
            "-t=ignored",
            "--base-image-cache=test-base-image-cache",
            "--project-cache=test-project-cache");
    Path ignoredContext = temporaryFolder.newFolder("ignored").toPath();
    CacheDirectories cacheDirectories = CacheDirectories.from(commonCliOptions, ignoredContext);

    assertThat(cacheDirectories.getBaseImageCache()).hasValue(Paths.get("test-base-image-cache"));
    assertThat(cacheDirectories.getProjectCache()).isEqualTo(Paths.get("test-project-cache"));
    assertThat(cacheDirectories.getApplicationLayersCache())
        .isEqualTo(Paths.get("test-project-cache").resolve("application-layers"));
    assertThat(cacheDirectories.getExplodedArtifactDirectory())
        .isEqualTo(Paths.get("test-project-cache").resolve("exploded-artifact"));
  }

  @Test
  public void testCacheDirectories_failIfContextIsNotDirectory() throws IOException {
    Path badContext = temporaryFolder.newFile().toPath();
    CommonCliOptions commonCliOptions =
        CommandLine.populateCommand(new CommonCliOptions(), "-t", "ignored");

    IllegalArgumentException exception =
        Assert.assertThrows(
            IllegalArgumentException.class,
            () -> CacheDirectories.from(commonCliOptions, badContext));
    assertThat(exception)
        .hasMessageThat()
        .isEqualTo("contextRoot must be a directory, but " + badContext.toString() + " is not.");
  }

  @Test
  public void testGetProjectCacheDirectoryFromProject_sameFileDifferentPaths() throws IOException {
    temporaryFolder.newFolder("ignored");
    Path path = temporaryFolder.getRoot().toPath();
    Path indirectPath = temporaryFolder.getRoot().toPath().resolve("ignored").resolve("..");

    assertThat(path).isNotEqualTo(indirectPath); // the general equality should not hold true
    assertThat(Files.isSameFile(path, indirectPath)).isTrue(); // path equality holds
    assertThat(CacheDirectories.getProjectCacheDirectoryFromProject(path))
        .isEqualTo(
            CacheDirectories.getProjectCacheDirectoryFromProject(
                indirectPath)); // our hash should hold
  }

  @Test
  public void testGetProjectCacheDirectoryFromProject_different() {
    assertThat(CacheDirectories.getProjectCacheDirectoryFromProject(Paths.get("1")))
        .isNotEqualTo(CacheDirectories.getProjectCacheDirectoryFromProject(Paths.get("2")));
  }
}
