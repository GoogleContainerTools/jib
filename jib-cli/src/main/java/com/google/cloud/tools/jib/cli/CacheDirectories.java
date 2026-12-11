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

import com.google.cloud.tools.jib.api.Containerizer;
import com.google.cloud.tools.jib.filesystem.FileOperations;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Charsets;
import com.google.common.base.Preconditions;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Optional;
import javax.annotation.Nullable;

/** A class to determine cache locations for any cli commands. */
public class CacheDirectories {

  private static final String APPLICATION_LAYER_CACHE_DIR = "application-layers";
  private static final String EXPLODED_ARTIFACT_DIR = "exploded-artifact";

  @Nullable private final Path baseImageCache;
  private final Path projectCache;

  /**
   * Creates a caches helper for CLI cache locations, creating the default project cache directory
   * with owner-only permissions when {@code --project-cache} is not configured.
   *
   * @param commonCliOptions cli options for user configured cache directories
   * @param contextRoot the context root, use the parent directory of single files, this context
   *     root must exist
   * @return an instance of CacheDirectories with cli specific cache locations
   * @throws IOException if creating the default project cache directory fails
   */
  public static CacheDirectories from(CommonCliOptions commonCliOptions, Path contextRoot)
      throws IOException {
    return from(commonCliOptions, contextRoot, Containerizer.DEFAULT_BASE_CACHE_DIRECTORY);
  }

  @VisibleForTesting
  static CacheDirectories from(
      CommonCliOptions commonCliOptions, Path contextRoot, Path defaultCacheHome)
      throws IOException {
    Preconditions.checkArgument(
        Files.isDirectory(contextRoot),
        "contextRoot must be a directory, but " + contextRoot.toString() + " is not.");
    Path projectCache;
    Optional<Path> configuredProjectCache = commonCliOptions.getProjectCache();
    if (configuredProjectCache.isPresent()) {
      projectCache = configuredProjectCache.get();
    } else {
      try {
        // Ensure each directory level is a real, owner-only directory so a permissive or symlinked
        // ancestor does not expose the project cache.
        Path cliCacheRoot =
            FileOperations.createOwnerOnlyDirectories(defaultCacheHome.resolve("jib-cli-cache"));
        Path projectsDir =
            FileOperations.createOwnerOnlyDirectories(cliCacheRoot.resolve("projects"));
        projectCache =
            FileOperations.createOwnerOnlyDirectories(
                projectsDir.resolve(getProjectCacheDirectoryFromProject(contextRoot)));
      } catch (IOException ex) {
        throw new IOException(
            "Unable to create default project cache directory under "
                + defaultCacheHome
                + " ("
                + ex
                + ") - you can try to configure --project-cache manually",
            ex);
      }
    }
    return new CacheDirectories(commonCliOptions.getBaseImageCache().orElse(null), projectCache);
  }

  @VisibleForTesting
  static String getProjectCacheDirectoryFromProject(Path path) {
    try {
      byte[] hashedBytes =
          MessageDigest.getInstance("SHA-256")
              .digest(path.toFile().getCanonicalPath().getBytes(Charsets.UTF_8));
      StringBuilder stringBuilder = new StringBuilder(2 * hashedBytes.length);
      for (byte b : hashedBytes) {
        stringBuilder.append(String.format("%02x", b));
      }
      return stringBuilder.toString();
    } catch (IOException | SecurityException ex) {
      throw new RuntimeException(
          "Unable to create cache directory for project path: "
              + path
              + " - you can try to configure --project-cache manually",
          ex);
    } catch (NoSuchAlgorithmException ex) {
      throw new RuntimeException(
          "SHA-256 algorithm implementation not found - might be a broken JVM");
    }
  }

  public CacheDirectories(@Nullable Path baseImageCache, Path projectCache) {
    this.baseImageCache = baseImageCache;
    this.projectCache = projectCache;
  }

  public Optional<Path> getBaseImageCache() {
    return Optional.ofNullable(baseImageCache);
  }

  public Path getProjectCache() {
    return projectCache;
  }

  public Path getApplicationLayersCache() {
    return projectCache.resolve(APPLICATION_LAYER_CACHE_DIR);
  }

  public Path getExplodedArtifactDirectory() {
    return projectCache.resolve(EXPLODED_ARTIFACT_DIR);
  }
}
