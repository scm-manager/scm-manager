/*
 * Copyright (c) 2020 - present Cloudogu GmbH
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU Affero General Public License as published by the Free
 * Software Foundation, version 3.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see https://www.gnu.org/licenses/.
 */

package sonia.scm.repository.spi;

import com.google.common.io.ByteSource;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.Before;
import org.junit.Test;
import sonia.scm.repository.RepositoryHookEvent;
import sonia.scm.repository.RepositoryHookType;
import sonia.scm.util.Archives;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class GitUnbundleCommandTest extends AbstractGitCommandTestBase {
  private GitUnbundleCommand unbundleCommand;
  private GitRepositoryHookEventFactory eventFactory;

  @Before
  public void initUnbundleCommand() {
    eventFactory = mock(GitRepositoryHookEventFactory.class);
    unbundleCommand = new GitUnbundleCommand(createContext(), eventFactory);
  }

  @Test
  public void shouldUnbundleRepositoryFiles() throws IOException {
    RepositoryHookEvent event = new RepositoryHookEvent(null, repository, RepositoryHookType.POST_RECEIVE);
    when(eventFactory.createPostReceiveEvent(eq(createContext()), any(), any(), any())).thenReturn(event);

    AtomicReference<RepositoryHookEvent> receivedEvent = new AtomicReference<>();

    String filePath = "test-input";
    String fileContent = "HeartOfGold";
    UnbundleCommandRequest unbundleCommandRequest = createUnbundleCommandRequestForFile(filePath, fileContent);
    unbundleCommandRequest.setPostEventSink(receivedEvent::set);

    unbundleCommand.unbundle(unbundleCommandRequest);

    assertFileWithContentWasCreated(createContext().getDirectory(), filePath, fileContent);

    assertThat(receivedEvent.get()).isSameAs(event);
  }

  @Test
  public void shouldUnbundleNestedRepositoryFiles() throws IOException {
    String filePath = "objects/pack/test-input";
    String fileContent = "hitchhiker";
    UnbundleCommandRequest unbundleCommandRequest = createUnbundleCommandRequestForFile(filePath, fileContent);

    unbundleCommand.unbundle(unbundleCommandRequest);

    assertFileWithContentWasCreated(createContext().getDirectory(), filePath, fileContent);
  }

  @Test
  public void shouldSkipImportedHooks() throws IOException {
    ByteArrayOutputStream archive = new ByteArrayOutputStream();
    try (TarArchiveOutputStream tar = Archives.createTarOutputStream(archive)) {
      tar.putArchiveEntry(new TarArchiveEntry("hooks/"));
      tar.closeArchiveEntry();
      addEntry(tar, "hooks/post-receive", "ignored");
      addEntry(tar, "./HOOKS./nested/file", "ignored");
      addEntry(tar, "objects/pack/test-input", "retained");
    }

    unbundleCommand.unbundle(new UnbundleCommandRequest(ByteSource.wrap(archive.toByteArray())));

    File directory = createContext().getDirectory();
    assertThat(new File(directory, "hooks/post-receive")).doesNotExist();
    assertThat(new File(directory, "HOOKS./nested/file")).doesNotExist();
    assertFileWithContentWasCreated(directory, "objects/pack/test-input", "retained");
  }

  @Test
  public void shouldPreserveServerConfig() throws IOException {
    Path directory = createContext().getDirectory().toPath();
    Path config = directory.resolve("config");
    byte[] originalConfig = Files.readAllBytes(config);
    ByteArrayOutputStream archive = new ByteArrayOutputStream();
    try (TarArchiveOutputStream tar = Archives.createTarOutputStream(archive)) {
      addEntry(tar, "config", "[core]\n\tbare = false\n");
      addEntry(tar, "./CONFIG.", "ignored");
      addEntry(tar, "config.lock", "ignored");
      addEntry(tar, "config.worktree", "ignored");
      addEntry(tar, "commondir", "ignored");
      addEntry(tar, ".git/config", "ignored");
    }

    unbundleCommand.unbundle(new UnbundleCommandRequest(ByteSource.wrap(archive.toByteArray())));

    assertThat(Files.readAllBytes(config)).isEqualTo(originalConfig);
    assertThat(directory.resolve("config.lock")).doesNotExist();
    assertThat(directory.resolve("config.worktree")).doesNotExist();
    assertThat(directory.resolve("commondir")).doesNotExist();
    assertThat(directory.resolve(".git")).doesNotExist();
  }

  private void assertFileWithContentWasCreated(File temp, String filePath, String fileContent) throws IOException {
    File createdFile = temp.toPath().resolve(filePath).toFile();
    assertThat(createdFile).exists();
    assertThat(createdFile).hasContent(fileContent);
  }

  private UnbundleCommandRequest createUnbundleCommandRequestForFile(String filePath, String fileContent) throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    TarArchiveOutputStream taos = Archives.createTarOutputStream(baos);
    addEntry(taos, filePath, fileContent);
    taos.finish();
    taos.close();

    ByteSource byteSource = ByteSource.wrap(baos.toByteArray());
    UnbundleCommandRequest unbundleCommandRequest = new UnbundleCommandRequest(byteSource);
    return unbundleCommandRequest;
  }

  private void addEntry(TarArchiveOutputStream taos, String name, String input) throws IOException {
    TarArchiveEntry entry = new TarArchiveEntry(name);
    byte[] data = input.getBytes();
    entry.setSize(data.length);
    taos.putArchiveEntry(entry);
    taos.write(data);
    taos.closeArchiveEntry();
  }
}
