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

package com.google.cloud.tools.jib.api;

import com.google.cloud.tools.jib.configuration.ImageConfiguration;
import com.google.cloud.tools.jib.docker.AnotherDockerClient;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.MoreExecutors;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.Mockito;

/** Tests for {@link Containerizer}. */
public class ContainerizerTest {

  @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

  @Test
  public void testTo() throws CacheDirectoryCreationException, InvalidImageReferenceException {
    RegistryImage registryImage = RegistryImage.named("registry/image");
    DockerDaemonImage dockerDaemonImage = DockerDaemonImage.named("daemon/image");
    TarImage tarImage = TarImage.at(Paths.get("ignored")).named("tar/image");
    DockerClient dockerClient = new AnotherDockerClient();

    verifyTo(Containerizer.to(registryImage));
    verifyTo(Containerizer.to(dockerDaemonImage));
    verifyTo(Containerizer.to(tarImage));
    verifyTo(Containerizer.to(dockerClient, dockerDaemonImage));
  }

  private void verifyTo(Containerizer containerizer) throws CacheDirectoryCreationException {
    Assert.assertTrue(containerizer.getAdditionalTags().isEmpty());
    Assert.assertFalse(containerizer.getExecutorService().isPresent());
    Assert.assertEquals(
        Containerizer.DEFAULT_BASE_CACHE_DIRECTORY,
        containerizer.getBaseImageLayersCacheDirectory());
    Assert.assertNotEquals(
        Containerizer.DEFAULT_BASE_CACHE_DIRECTORY,
        containerizer.getApplicationLayersCacheDirectory());
    Assert.assertFalse(containerizer.getAllowInsecureRegistries());
    Assert.assertEquals("jib-core", containerizer.getToolName());

    ExecutorService executorService = MoreExecutors.newDirectExecutorService();
    containerizer
        .withAdditionalTag("tag1")
        .withAdditionalTag("tag2")
        .setExecutorService(executorService)
        .setBaseImageLayersCache(Paths.get("base/image/layers"))
        .setApplicationLayersCache(Paths.get("application/layers"))
        .setAllowInsecureRegistries(true)
        .setToolName("tool")
        .setEnablePlatformTags(true);

    Assert.assertEquals(ImmutableSet.of("tag1", "tag2"), containerizer.getAdditionalTags());
    Assert.assertTrue(containerizer.getExecutorService().isPresent());
    Assert.assertSame(executorService, containerizer.getExecutorService().get());
    Assert.assertEquals(
        Paths.get("base/image/layers"), containerizer.getBaseImageLayersCacheDirectory());
    Assert.assertEquals(
        Paths.get("application/layers"), containerizer.getApplicationLayersCacheDirectory());
    Assert.assertTrue(containerizer.getAllowInsecureRegistries());
    Assert.assertEquals("tool", containerizer.getToolName());
    Assert.assertTrue(containerizer.getEnablePlatformTags());
  }

  @Test
  public void testWithAdditionalTag() throws InvalidImageReferenceException {
    Containerizer containerizer = Containerizer.to(DockerDaemonImage.named("image"));

    containerizer.withAdditionalTag("tag");
    try {
      containerizer.withAdditionalTag("+invalid+");
      Assert.fail();
    } catch (IllegalArgumentException ex) {
      Assert.assertEquals("invalid tag '+invalid+'", ex.getMessage());
    }
  }

  @Test
  public void testGetImageConfiguration_registryImage() throws InvalidImageReferenceException {
    CredentialRetriever credentialRetriever = Mockito.mock(CredentialRetriever.class);
    Containerizer containerizer =
        Containerizer.to(
            RegistryImage.named("registry/image").addCredentialRetriever(credentialRetriever));

    ImageConfiguration imageConfiguration = containerizer.getImageConfiguration();
    Assert.assertEquals("registry/image", imageConfiguration.getImage().toString());
    Assert.assertEquals(
        Arrays.asList(credentialRetriever), imageConfiguration.getCredentialRetrievers());
  }

  @Test
  public void testGetImageConfiguration_dockerDaemonImage() throws InvalidImageReferenceException {
    Containerizer containerizer = Containerizer.to(DockerDaemonImage.named("docker/daemon/image"));

    ImageConfiguration imageConfiguration = containerizer.getImageConfiguration();
    Assert.assertEquals("docker/daemon/image", imageConfiguration.getImage().toString());
    Assert.assertEquals(0, imageConfiguration.getCredentialRetrievers().size());
  }

  @Test
  public void testGetImageConfiguration_tarImage() throws InvalidImageReferenceException {
    Containerizer containerizer =
        Containerizer.to(TarImage.at(Paths.get("output/file")).named("tar/image"));

    ImageConfiguration imageConfiguration = containerizer.getImageConfiguration();
    Assert.assertEquals("tar/image", imageConfiguration.getImage().toString());
    Assert.assertEquals(0, imageConfiguration.getCredentialRetrievers().size());
  }

  @Test
  public void testGetApplicationLayersCacheDirectory_defaults()
      throws InvalidImageReferenceException, CacheDirectoryCreationException, IOException {
    Containerizer containerizer = Containerizer.to(RegistryImage.named("registry/image"));
    Path applicationLayersCache = containerizer.getApplicationLayersCacheDirectory();
    Path expectedCacheDir =
        Containerizer.DEFAULT_BASE_CACHE_DIRECTORY.resolve(
            Containerizer.DEFAULT_APPLICATION_CACHE_DIRECTORY_NAME);
    Assert.assertTrue(Files.isSameFile(expectedCacheDir, applicationLayersCache));
  }

  @Test
  public void testGetApplicationLayersCacheDirectory_createsDirectory()
      throws InvalidImageReferenceException, CacheDirectoryCreationException, IOException {
    Path cacheHome = temporaryFolder.newFolder("cache-home").toPath();
    Containerizer containerizer = Containerizer.to(RegistryImage.named("registry/image"));

    Path applicationLayersCache = containerizer.getApplicationLayersCacheDirectory(cacheHome);

    Path expectedCacheDir =
        cacheHome.resolve(Containerizer.DEFAULT_APPLICATION_CACHE_DIRECTORY_NAME);
    Assert.assertEquals(expectedCacheDir, applicationLayersCache);
    Assert.assertTrue(Files.isDirectory(applicationLayersCache));
  }

  @Test
  public void testGetApplicationLayersCacheDirectory_setsOwnerOnlyPermissions()
      throws InvalidImageReferenceException, CacheDirectoryCreationException, IOException {
    Path cacheHome = temporaryFolder.newFolder("cache-home").toPath();
    Assume.assumeTrue(cacheHome.getFileSystem().supportedFileAttributeViews().contains("posix"));
    Containerizer containerizer = Containerizer.to(RegistryImage.named("registry/image"));

    Path applicationLayersCache = containerizer.getApplicationLayersCacheDirectory(cacheHome);

    Assert.assertEquals(
        PosixFilePermissions.fromString("rwx------"),
        Files.getPosixFilePermissions(applicationLayersCache));
  }

  @Test
  public void testGetApplicationLayersCacheDirectory_rejectsSymbolicLink()
      throws InvalidImageReferenceException, IOException {
    Path cacheHome = temporaryFolder.newFolder("cache-home").toPath();
    // Gate on POSIX because unprivileged symlink creation is not guaranteed on Windows.
    Assume.assumeTrue(cacheHome.getFileSystem().supportedFileAttributeViews().contains("posix"));
    Path externalTarget = temporaryFolder.newFolder("external").toPath();
    Path symlink = cacheHome.resolve(Containerizer.DEFAULT_APPLICATION_CACHE_DIRECTORY_NAME);
    Files.createSymbolicLink(symlink, externalTarget);
    Containerizer containerizer = Containerizer.to(RegistryImage.named("registry/image"));

    CacheDirectoryCreationException exception =
        Assert.assertThrows(
            CacheDirectoryCreationException.class,
            () -> containerizer.getApplicationLayersCacheDirectory(cacheHome));
    Assert.assertNotNull(exception.getCause());
    Assert.assertNotNull(exception.getCause().getMessage());
    Assert.assertTrue(
        exception.getCause().getMessage(),
        exception.getCause().getMessage().contains("symbolic link"));
  }
}
