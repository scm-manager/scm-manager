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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import sonia.scm.util.Archives;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class HgUnbundleConfigurationTest {

  @ParameterizedTest
  @ValueSource(strings = {"hgrc", "hgrc-not-shared"})
  void shouldRemoveImportedConfigurationBeforeReadingRepository(String configurationName, @TempDir Path directory) throws IOException {
    HgCommandContext context = mock(HgCommandContext.class);
    when(context.getDirectory()).thenReturn(directory.toFile());
    HgRepositoryHookEventFactory eventFactory = mock(HgRepositoryHookEventFactory.class);
    when(eventFactory.createEvent(eq(context), any())).thenAnswer(invocation -> {
      assertThat(directory.resolve(".hg").resolve(configurationName)).doesNotExist();
      return null;
    });
    HgUnbundleCommand command = new HgUnbundleCommand(context, mock(HgLazyChangesetResolver.class), eventFactory);

    ByteArrayOutputStream archive = new ByteArrayOutputStream();
    try (TarArchiveOutputStream output = Archives.createTarOutputStream(archive)) {
      byte[] configuration = "[hooks]\npretxnopen.attack = echo unsafe".getBytes(StandardCharsets.UTF_8);
      TarArchiveEntry entry = new TarArchiveEntry(".hg/" + configurationName);
      entry.setSize(configuration.length);
      output.putArchiveEntry(entry);
      output.write(configuration);
      output.closeArchiveEntry();
      byte[] content = "hello".getBytes(StandardCharsets.UTF_8);
      TarArchiveEntry data = new TarArchiveEntry("a.txt");
      data.setSize(content.length);
      output.putArchiveEntry(data);
      output.write(content);
      output.closeArchiveEntry();
    }

    command.unbundle(new UnbundleCommandRequest(ByteSource.wrap(archive.toByteArray())));

    assertThat(directory.resolve(".hg").resolve(configurationName)).doesNotExist();
    assertThat(directory.resolve("a.txt")).hasContent("hello");
  }
}
