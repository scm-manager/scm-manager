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

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import sonia.scm.AlreadyExistsException;
import sonia.scm.NoChangesMadeException;
import sonia.scm.NotFoundException;
import sonia.scm.ScmConstraintViolationException;
import sonia.scm.repository.Person;
import sonia.scm.repository.work.NoneCachingWorkingCopyPool;
import sonia.scm.repository.work.WorkdirProvider;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.regex.Matcher;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class HgModifyCommandTest extends AbstractHgCommandTestBase {

  private HgModifyCommand hgModifyCommand;

  @TempDir
  public File temporaryFolder;

  @Override
  protected String getZippedRepositoryResource() {
    return "sonia/scm/repository/spi/scm-hg-spi-modify-test.zip";
  }

  @BeforeEach
  public void initHgModifyCommand() {
    SimpleHgWorkingCopyFactory workingCopyFactory = new SimpleHgWorkingCopyFactory(new NoneCachingWorkingCopyPool(new WorkdirProvider(null, repositoryLocationResolver)), new SimpleMeterRegistry()) {
      @Override
      public void configure(org.javahg.commands.PullCommand pullCommand) {
        // we do not want to configure http hooks in this unit test
      }
    };
    hgModifyCommand = new HgModifyCommand(cmdContext, workingCopyFactory);
  }

  @Test
  public void shouldRemoveFiles() {
    ModifyCommandRequest request = prepareModifyCommandRequest();
    request.addRequest(new ModifyCommandRequest.DeleteFileRequest("a.txt", false));

    String result = hgModifyCommand.execute(request);

    assertThat(cmdContext.open().tip().getNode()).isEqualTo(result);
    assertThat(cmdContext.open().tip().getDeletedFiles().size()).isEqualTo(1);
  }

  @Test
  public void shouldReadAndRemoveFileWithLeadingDashes() throws IOException {
    String path = "--README.txt";
    File content = new File(temporaryFolder, "abcd");
    Files.writeString(content.toPath(), "example\n");
    ModifyCommandRequest create = prepareModifyCommandRequest();
    create.addRequest(new ModifyCommandRequest.CreateFileRequest(path, content, false));
    String revision = hgModifyCommand.execute(create);

    CatCommandRequest cat = new CatCommandRequest();
    cat.setPath(path);
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    new HgCatCommand(cmdContext).getCatResult(cat, output);
    assertThat(output.toString(UTF_8)).isEqualTo("example\n");

    BlameCommandRequest blame = new BlameCommandRequest();
    blame.setPath(path);
    assertThat(new HgBlameCommand(cmdContext).getBlameResult(blame).getLine(0).getRevision()).isEqualTo(revision);

    LogCommandRequest log = new LogCommandRequest();
    log.setPath(path);
    HgLogCommand hgLogCommand = new HgLogCommand(cmdContext);
    log.setPagingLimit(-1);
    assertThat(hgLogCommand.getChangesets(log).getTotal()).hasValue(1);
    log.setPagingLimit(1);
    assertThat(hgLogCommand.getChangesets(log).getTotal()).hasValue(1);

    ModifyCommandRequest delete = prepareModifyCommandRequest();
    delete.addRequest(new ModifyCommandRequest.DeleteFileRequest(path, false));
    hgModifyCommand.execute(delete);
    assertThat(cmdContext.open().tip().getDeletedFiles()).containsExactly(path);
  }

  @Test
  public void shouldRemoveDirectoriesRecursively() {
    ModifyCommandRequest request = prepareModifyCommandRequest();
    request.addRequest(new ModifyCommandRequest.DeleteFileRequest("c", true));

    String result = hgModifyCommand.execute(request);

    assertThat(cmdContext.open().tip().getNode()).isEqualTo(result);
    assertThat(cmdContext.open().tip().getDeletedFiles().size()).isEqualTo(2);
  }

  @Test
  public void shouldCreateFilesWithoutOverwrite() throws IOException {
    File testFile = new File(temporaryFolder, "temporaryFile");
    testFile.createNewFile();

    ModifyCommandRequest request = prepareModifyCommandRequest();
    request.addRequest(new ModifyCommandRequest.CreateFileRequest("Answer.txt", testFile, false));

    String changeSet = hgModifyCommand.execute(request);

    assertThat(cmdContext.open().tip().getNode()).isEqualTo(changeSet);
    assertThat(cmdContext.open().tip().getAddedFiles().size()).isEqualTo(1);
  }

  @Test
  public void shouldOverwriteExistingFiles() throws IOException {
    File testFile = new File(temporaryFolder, "temporaryFile");

    try (FileOutputStream fos = new FileOutputStream(testFile)) {
      fos.write(42);
    }
    ModifyCommandRequest request = prepareModifyCommandRequest();
    request.addRequest(new ModifyCommandRequest.CreateFileRequest("a.txt", testFile, true));

    String changeSet2 = hgModifyCommand.execute(request);

    assertThat(cmdContext.open().tip().getNode()).isEqualTo(changeSet2);
    assertThat(cmdContext.open().tip().getModifiedFiles().size()).isEqualTo(1);
    assertThat(cmdContext.open().tip().getModifiedFiles().get(0)).isEqualTo("a.txt");
  }

  @Test
  public void shouldThrowFileAlreadyExistsException() throws IOException {

    File testFile = new File(temporaryFolder, "temporaryFile");
    try (FileOutputStream fos = new FileOutputStream(testFile)) {
      fos.write(21);
    }

    ModifyCommandRequest request = prepareModifyCommandRequest();
    request.addRequest(new ModifyCommandRequest.CreateFileRequest("Answer.txt", testFile, false));

    hgModifyCommand.execute(request);

    try (FileOutputStream fos = new FileOutputStream(testFile)) {
      fos.write(42);
    }
    ModifyCommandRequest request2 = new ModifyCommandRequest();
    request2.setCommitMessage(" Now i really found the answer");
    request.setAuthor(new Person("Arthur Dent", "dent@hitchhiker.com"));
    request2.addRequest(new ModifyCommandRequest.CreateFileRequest("Answer.txt", testFile, false));

    assertThatThrownBy(() -> hgModifyCommand.execute(request2)).isInstanceOf(AlreadyExistsException.class);
  }

  @Test
  public void shouldModifyExistingFile() throws IOException {
    File testFile = new File(temporaryFolder, "a.txt");

    try (FileOutputStream fos = new FileOutputStream(testFile)) {
      fos.write(42);
    }
    ModifyCommandRequest request = prepareModifyCommandRequest();
    request.addRequest(new ModifyCommandRequest.ModifyFileRequest("a.txt", testFile));

    String changeSet2 = hgModifyCommand.execute(request);

    assertThat(cmdContext.open().tip().getNode()).isEqualTo(changeSet2);
    assertThat(cmdContext.open().tip().getModifiedFiles().size()).isEqualTo(1);
    assertThat(cmdContext.open().tip().getModifiedFiles().get(0)).isEqualTo(testFile.getName());
  }

  @Test
  public void shouldThrowNotFoundExceptionIfFileDoesNotExist() throws IOException {
    File testFile = new File(temporaryFolder, "Answer.txt");

    try (FileOutputStream fos = new FileOutputStream(testFile)) {
      fos.write(42);
    }
    ModifyCommandRequest request = prepareModifyCommandRequest();
    request.addRequest(new ModifyCommandRequest.ModifyFileRequest("Answer.txt", testFile));

    assertThatThrownBy(() ->hgModifyCommand.execute(request)).isInstanceOf(NotFoundException.class);
  }

  @Test
  public void shouldThrowNPEIfAuthorIsMissing() throws IOException {
    File testFile = new File(temporaryFolder, "temporaryFile");
    testFile.createNewFile();

    ModifyCommandRequest request = new ModifyCommandRequest();
    request.addRequest(new ModifyCommandRequest.CreateFileRequest("Answer.txt", testFile, false));
    request.setCommitMessage("I found the answer");
    assertThatThrownBy(() -> hgModifyCommand.execute(request)).isInstanceOf(NullPointerException.class);
  }

  @Test
  public void shouldThrowNPEIfCommitMessageIsMissing() throws IOException {
    File testFile = new File(temporaryFolder, "temporaryFile");
    testFile.createNewFile();

    ModifyCommandRequest request = new ModifyCommandRequest();
    request.addRequest(new ModifyCommandRequest.CreateFileRequest("Answer.txt", testFile, false));
    request.setAuthor(new Person("Arthur Dent", "dent@hitchhiker.com"));
    assertThatThrownBy(() -> hgModifyCommand.execute(request)).isInstanceOf(NullPointerException.class);
  }

  @Test
  public void shouldThrowNoChangesMadeExceptionIfEmptyLocalChangesetAfterRequest() {
    assertThatThrownBy(() -> hgModifyCommand.execute(new ModifyCommandRequest())).isInstanceOf(NoChangesMadeException.class);
  }

  @Test
  public void shouldExtractSimpleMessage() {
    Matcher matcher = AbstractWorkingCopyCommand.HG_MESSAGE_PATTERN.matcher("[SCM] This is a simple message");
    matcher.matches();
    assertThat(matcher.group(1)).isEqualTo("This is a simple message");
  }

  @Test
  public void shouldExtractErrorMessage() {
    Matcher matcher = AbstractWorkingCopyCommand.HG_MESSAGE_PATTERN.matcher("[SCM] Error: This is an error message");
    matcher.matches();
    assertThat(matcher.group(1)).isEqualTo("This is an error message");
  }

  @Test
  public void shouldFailIfPathInHgMetadata() throws IOException {
    File testFile = new File(temporaryFolder, "a.txt");

    try (FileOutputStream fos = new FileOutputStream(testFile)) {
      fos.write(42);
    }
    ModifyCommandRequest request = prepareModifyCommandRequest();
    request.addRequest(new ModifyCommandRequest.CreateFileRequest(".hg/some.txt", testFile, true));

    assertThatThrownBy(() -> hgModifyCommand.execute(request)).isInstanceOf(ScmConstraintViolationException.class);
  }

  @Test
  public void shouldThrowErrorIfRelativePathIsOutsideOfWorkdir() {
    ModifyCommandRequest request = prepareModifyCommandRequest();
    request.addRequest(new ModifyCommandRequest.MoveRequest("a.txt", "/../../../../g.txt", false));

    assertThatThrownBy(() -> hgModifyCommand.execute(request)).isInstanceOf(ScmConstraintViolationException.class);
  }

  @Test
  public void shouldRenameFile() {
    ModifyCommandRequest request = prepareModifyCommandRequest();
    request.addRequest(new ModifyCommandRequest.MoveRequest("a.txt", "/g.txt", false));

    hgModifyCommand.execute(request);
    assertThat(cmdContext.open().tip().getDeletedFiles()).contains(new File("a.txt").toString());
    assertThat(cmdContext.open().tip().getAddedFiles()).contains(new File("g.txt").toString());
  }

  @Test
  public void shouldThrowAlreadyExistsException() {
    ModifyCommandRequest request = prepareModifyCommandRequest();
    request.addRequest(new ModifyCommandRequest.MoveRequest("a.txt", "/c", false));

    assertThatThrownBy(() -> hgModifyCommand.execute(request)).isInstanceOf(AlreadyExistsException.class);
  }

  @Test
  public void shouldRenameFolder() {
    ModifyCommandRequest request = prepareModifyCommandRequest();
    request.addRequest(new ModifyCommandRequest.MoveRequest("c", "/notc", false));

    hgModifyCommand.execute(request);
    assertThat(cmdContext.open().tip().getDeletedFiles()).contains(new File("c/d.txt").toString());
    assertThat(cmdContext.open().tip().getDeletedFiles()).contains(new File("c/e.txt").toString());
    assertThat(cmdContext.open().tip().getAddedFiles()).contains(new File("notc/d.txt").toString());
    assertThat(cmdContext.open().tip().getAddedFiles()).contains(new File("notc/e.txt").toString());
  }

  @Test
  public void shouldMoveFileToExistingFolder() {
    ModifyCommandRequest request = prepareModifyCommandRequest();
    request.addRequest(new ModifyCommandRequest.MoveRequest("a.txt", "/c/z.txt", false));

    hgModifyCommand.execute(request);
    assertThat(cmdContext.open().tip().getDeletedFiles()).contains(new File("a.txt").toString());
    assertThat(cmdContext.open().tip().getAddedFiles()).contains(new File("c/z.txt").toString());
    assertThat(cmdContext.open().tip().getDeletedFiles()).doesNotContain(new File("c/d.txt").toString());
    assertThat(cmdContext.open().tip().getDeletedFiles()).doesNotContain(new File("c/e.txt").toString());
  }

  @Test
  public void shouldMoveFolderToExistingFolder() {
    ModifyCommandRequest request = prepareModifyCommandRequest();
    request.addRequest(new ModifyCommandRequest.MoveRequest("g/h", "/y/h", false));

    hgModifyCommand.execute(request);
    assertThat(cmdContext.open().tip().getDeletedFiles()).contains(new File("g/h/j.txt").toString());
    assertThat(cmdContext.open().tip().getAddedFiles()).contains(new File("y/h/j.txt").toString());
  }

  @Test
  public void shouldMoveFileToNonExistentFolder() {
    ModifyCommandRequest request = prepareModifyCommandRequest();
    request.addRequest(new ModifyCommandRequest.MoveRequest("a.txt", "/y/z.txt", false));

    hgModifyCommand.execute(request);
    assertThat(cmdContext.open().tip().getDeletedFiles()).contains(new File("a.txt").toString());
    assertThat(cmdContext.open().tip().getAddedFiles()).contains(new File("y/z.txt").toString());
  }

  @Test
  public void shouldMoveFolderToNonExistentFolder() {
    ModifyCommandRequest request = prepareModifyCommandRequest();
    request.addRequest(new ModifyCommandRequest.MoveRequest("c", "/j/k/c", false));

    hgModifyCommand.execute(request);
    assertThat(cmdContext.open().tip().getDeletedFiles()).contains(new File("c/d.txt").toString());
    assertThat(cmdContext.open().tip().getDeletedFiles()).contains(new File("c/e.txt").toString());
    assertThat(cmdContext.open().tip().getAddedFiles()).contains(new File("j/k/c/d.txt").toString());
    assertThat(cmdContext.open().tip().getAddedFiles()).contains(new File("j/k/c/e.txt").toString());
  }

  @Test
  public void shouldMoveFileWithOverwrite() {
    ModifyCommandRequest request = prepareModifyCommandRequest();
    request.addRequest(new ModifyCommandRequest.MoveRequest("a.txt", "b.txt", true));

    hgModifyCommand.execute(request);
    assertThat(cmdContext.open().tip().getDeletedFiles()).contains(new File("a.txt").toString());
    assertThat(cmdContext.open().tip().getModifiedFiles()).contains(new File("b.txt").toString());
  }

  @Test
  public void shouldFailMoveAndKeepFilesWhenSourceAndTargetAreTheSame() {
    ModifyCommandRequest request = prepareModifyCommandRequest();
    request.addRequest(new ModifyCommandRequest.MoveRequest("c", "c", false));

    assertThatThrownBy(() -> hgModifyCommand.execute(request)).isInstanceOf(AlreadyExistsException.class);
  }

  private ModifyCommandRequest prepareModifyCommandRequest() {
    ModifyCommandRequest request = new ModifyCommandRequest();
    request.setCommitMessage("Make some changes");
    request.setAuthor(new Person("Arthur Dent", "dent@hitchhiker.com"));
    return request;
  }
}
