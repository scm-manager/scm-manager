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

import sonia.scm.repository.api.MirrorFailureReason;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.google.inject.util.Providers;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.junit.http.AppServer;
import org.eclipse.jgit.junit.http.SimpleHttpServer;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevObject;
import org.eclipse.jgit.revwalk.RevWalk;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.mockito.Spy;
import sonia.scm.api.v2.resources.GitRepositoryConfigStoreProvider;
import sonia.scm.config.ScmConfiguration;
import sonia.scm.net.GlobalProxyConfiguration;
import sonia.scm.net.HttpURLConnectionFactory;
import sonia.scm.repository.GitChangesetConverterFactory;
import sonia.scm.repository.GitConfig;
import sonia.scm.repository.GitHeadModifier;
import sonia.scm.repository.GitRepositoryHandler;
import sonia.scm.repository.GitUtil;
import sonia.scm.repository.api.MirrorCommandBuilder;
import sonia.scm.repository.api.MirrorCommandResult;
import sonia.scm.repository.api.MirrorFilter;
import sonia.scm.repository.api.SimpleUsernamePasswordCredential;
import sonia.scm.repository.work.NoneCachingWorkingCopyPool;
import sonia.scm.repository.work.SimpleWorkingCopyFactory;
import sonia.scm.repository.work.WorkdirProvider;
import sonia.scm.repository.work.WorkingCopy;
import sonia.scm.security.GPG;
import sonia.scm.store.InMemoryConfigurationStoreFactory;
import sonia.scm.util.IOUtil;

import javax.net.ssl.TrustManager;
import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.AdditionalMatchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentCaptor.forClass;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static sonia.scm.repository.api.MirrorCommandResult.ResultType.FAILED;
import static sonia.scm.repository.api.MirrorCommandResult.ResultType.OK;
import static sonia.scm.repository.api.MirrorCommandResult.ResultType.REJECTED_UPDATES;
import static sonia.scm.repository.spi.GitMirrorCommand.RefType.BRANCH;

public class GitMirrorCommandTest extends AbstractGitCommandTestBase {

  public static final List<String> BRANCHES = asList("master", "one", "two", "three");

  @Rule
  public BindTransportProtocolRule transportProtocolRule = new BindTransportProtocolRule();

  public static final Consumer<MirrorCommandRequest> ACCEPT_ALL = r -> {
  };
  public static final Consumer<MirrorCommandRequest> REJECT_ALL = r -> r.setFilter(new DenyAllMirrorFilter());
  private final GPG gpg = mock(GPG.class);
  private final GitChangesetConverterFactory gitChangesetConverterFactory = new GitChangesetConverterFactory(gpg);
  private final GitTagConverter gitTagConverter = new GitTagConverter(gpg);

  private File clone;
  private File workdirAfterClose;
  private GitMirrorCommand command;
  private String initialWorkingCopyBranch;
  private Repository workingCopyRepository;

  private final GitHeadModifier gitHeadModifier = mock(GitHeadModifier.class);

  private final GitRepositoryConfigStoreProvider storeProvider = mock(GitRepositoryConfigStoreProvider.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final LfsLoader lfsLoader = mock(LfsLoader.class);

  private final HttpURLConnectionFactory httpConnectionFactory = spy(new HttpURLConnectionFactory(
    new GlobalProxyConfiguration(new ScmConfiguration()), Providers.of(mock(TrustManager.class))
  ));

  @Before
  public void bendContextToNewRepository() throws IOException, GitAPIException {
    clone = tempFolder.newFolder();
    Git.init()
      .setInitialBranch("master")
      .setBare(true)
      .setDirectory(clone)
      .call();

    GitContext emptyContext = createMirrorContext(clone);
    SimpleGitWorkingCopyFactory workingCopyFactory =
      new SimpleGitWorkingCopyFactory(
        new KeepingWorkingCopyPool(new WorkdirProvider(null, repositoryLocationResolver)),
        new SimpleMeterRegistry()
      );

    MirrorHttpConnectionProvider mirrorHttpConnectionProvider = new MirrorHttpConnectionProvider(httpConnectionFactory);

    command = new GitMirrorCommand(
      emptyContext,
      mirrorHttpConnectionProvider,
      gitChangesetConverterFactory,
      gitTagConverter,
      workingCopyFactory,
      gitHeadModifier,
      storeProvider,
      lfsLoader, registry);
  }

  @After
  public void cleanupWorkdir() {
    if (workdirAfterClose != null) {
      IOUtil.deleteSilently(workdirAfterClose);
    }
  }

  @Test
  public void shouldCreateInitialMirror() throws IOException, GitAPIException {
    MirrorCommandResult result = callMirrorCommand();

    assertThat(result.getResult()).isEqualTo(OK);
    assertThat(
      registry.get("scm.repository.mirror.sync.refs.updated")
        .tag("repository_type", "git")
        .counter()
        .count()
    ).isEqualTo(11);
    assertThat(result.getLog()).contains("Branches:")
      .contains("- 000000000..fcd0ef183 master (new)")
      .contains("- 000000000..3f76a12f0 test-branch (new)")
      .contains("Tags:")
      .contains("- 000000000..86a6645ec test-tag (new)");

    try (Git createdMirror = Git.open(clone)) {
      assertThat(createdMirror.branchList().call()).isNotEmpty();
      assertThat(createdMirror.tagList().call()).isNotEmpty();
    }
  }

  @Test
  public void shouldRejectEmptyInitialMirror() throws IOException, GitAPIException {
    assertThrows(IllegalStateException.class, () -> callMirrorCommand(repositoryDirectory.getAbsolutePath(), c ->
      c.setFilter(new MirrorFilter() {
        @Override
        public Filter getFilter(FilterContext context) {
          return new Filter() {
            @Override
            public Result acceptBranch(BranchUpdate branch) {
              return Result.reject("nothing accepted");
            }

            @Override
            public Result acceptTag(TagUpdate tag) {
              return Result.reject("nothing accepted");
            }
          };
        }
      })
    ));

    try (Git createdMirror = Git.open(clone)) {
      assertThat(createdMirror.branchList().call()).isEmpty();
      assertThat(createdMirror.tagList().call()).isEmpty();
    }
  }

  @Test
  public void shouldAcceptOnlyTagInInitialMirror() {
    assertThrows(IllegalStateException.class, () ->
      callMirrorCommand(repositoryDirectory.getAbsolutePath(), c ->
        c.setFilter(new MirrorFilter() {
          @Override
          public Filter getFilter(FilterContext context) {
            return new Filter() {
              @Override
              public Result acceptBranch(BranchUpdate branch) {
                return Result.reject("nothing accepted");
              }
            };
          }
        })
      ));
  }

  @Test
  public void shouldFilterMasterBranchWhenFilteredOnInitialMirror() throws IOException, GitAPIException {
    assertMasterIsRejectedOnInitialMirror("master");
  }

  @Test
  public void shouldFilterMasterBranchWhenTemporaryHeadIsMain() throws IOException, GitAPIException {
    assertMasterIsRejectedOnInitialMirror("main");
  }

  private void assertMasterIsRejectedOnInitialMirror(String initialBranch) throws IOException, GitAPIException {
    initialWorkingCopyBranch = initialBranch;
    MirrorCommandResult result = callMirrorCommand(repositoryDirectory.getAbsolutePath(), c ->
      c.setFilter(new MirrorFilter() {
        @Override
        public Filter getFilter(FilterContext context) {
          return new Filter() {
            @Override
            public Result acceptBranch(BranchUpdate branch) {
              if (branch.getBranchName().equals("master")) {
                return Result.reject("master not accepted");
              } else {
                return Result.accept();
              }
            }
          };
        }
      }));

    assertThat(result.getResult()).isEqualTo(REJECTED_UPDATES);
    assertThat(result.getLog())
      .contains("- 000000000..fcd0ef183 master (update rejected: master not accepted)");

    try (Git createdMirror = Git.open(clone)) {
      assertThat(createdMirror.branchList().call().stream().filter(r -> r.getName().contains("master")).findAny())
        .isEmpty();
    }
    try (Repository workdirRepository = GitUtil.open(workdirAfterClose)) {
      assertThat(workdirRepository.findRef(Constants.HEAD).getTarget().getName()).isNotEqualTo("refs/heads/master");
    }
    verify(gitHeadModifier)
      .ensure(eq(repository), not(eq("master")));
  }

  @Test
  public void shouldRemoveExcludedInitialHeadBeforeReloadingLfs() throws IOException, GitAPIException {
    initialWorkingCopyBranch = "master";
    MirrorCommandResult result = callMirrorCommand(repositoryDirectory.getAbsolutePath(), request -> {
      request.setReloadLfs(true);
      request.setFilter(new MirrorFilter() {
        @Override
        public Filter getFilter(FilterContext context) {
          return new Filter() {
            @Override
            public Result acceptBranch(BranchUpdate branch) {
              return "master".equals(branch.getBranchName()) ? Result.remove() : Result.accept();
            }
          };
        }
      });
    });

    assertThat(result.getResult()).isEqualTo(OK);
    try (Git destination = Git.open(clone); Repository workingCopy = GitUtil.open(workdirAfterClose)) {
      assertThat(findBranch(destination, "master")).isEmpty();
      assertThat(workingCopy.exactRef("refs/heads/master")).isNull();
    }
    org.mockito.ArgumentCaptor<Collection<ObjectId>> accepted = forClass(Collection.class);
    verify(lfsLoader).load(any(), any(), any(), any(), eq(repository), any(), accepted.capture(), any());
    assertThat(accepted.getValue()).doesNotContain(ObjectId.fromString("fcd0ef1831e4002ac43ea539f4094334c79ea9ec"));
  }

  @Test
  public void shouldNotPublishRefsWhenRejectedRefCannotBeDeleted() throws IOException, GitAPIException {
    initialWorkingCopyBranch = "main";
    MirrorCommandResult result = callMirrorCommand(repositoryDirectory.getAbsolutePath(), request ->
      request.setFilter(new MirrorFilter() {
        @Override
        public Filter getFilter(FilterContext context) {
          try {
            Files.createFile(workingCopyRepository.getDirectory().toPath().resolve("refs/heads/master.lock"));
          } catch (IOException e) {
            throw new AssertionError(e);
          }
          return new Filter() {
            @Override
            public Result acceptBranch(BranchUpdate branch) {
              return "master".equals(branch.getBranchName()) ? Result.reject() : Result.accept();
            }

            @Override
            public Result acceptTag(TagUpdate tag) {
              return Result.reject();
            }
          };
        }
      })
    );

    assertThat(result.getResult()).isEqualTo(FAILED);
    try (Git destination = Git.open(clone)) {
      assertThat(destination.branchList().call()).isEmpty();
      assertThat(destination.tagList().call()).isEmpty();
    }
    verify(gitHeadModifier, never()).ensure(any(), any());
    verify(storeProvider, never()).setDefaultBranch(any(), any());
  }

  @Test
  public void shouldCreateEmptyLogWhenNoChangesFound() {
    callMirrorCommand();

    MirrorCommandResult result = callUpdate(ACCEPT_ALL);

    assertThat(result.getResult()).isEqualTo(OK);
    assertThat(result.getLog()).containsExactly("No updates found");
  }

  @Test
  public void shouldSwitchSourceWithUnrelatedHistoryAndMatchingBranchAndTagNames() throws Exception {
    callMirrorCommand();

    try (Git source = createIndependentSource("master")) {
      source.tag().setName("test-tag").setAnnotated(false).call();
      ObjectId replacement = source.getRepository().resolve(Constants.HEAD);

      MirrorCommandResult result = callUpdate(r -> r.setSourceUrl(source.getRepository().getWorkTree().getAbsolutePath()));

      assertThat(result.getResult()).isEqualTo(OK);
      try (Git destination = Git.open(clone)) {
        assertThat(destination.getRepository().resolve("refs/heads/master")).isEqualTo(replacement);
        assertThat(destination.getRepository().resolve("refs/tags/test-tag")).isEqualTo(replacement);
        assertThat(findBranch(destination, "test-branch")).isEmpty();
      }
    }
  }

  @Test
  public void shouldReplaceAllBranchesAndTagsWhenSwitchingSource() throws Exception {
    callMirrorCommand();

    try (Git source = createIndependentSource("replacement")) {
      source.tag().setName("replacement-tag").setAnnotated(false).call();
      ObjectId replacement = source.getRepository().resolve(Constants.HEAD);

      MirrorCommandResult result = callUpdate(r -> r.setSourceUrl(source.getRepository().getWorkTree().getAbsolutePath()));

      assertThat(result.getResult()).isEqualTo(OK);
      try (Git destination = Git.open(clone)) {
        assertThat(destination.branchList().call()).extracting(Ref::getName).containsExactly("refs/heads/replacement");
        assertThat(destination.tagList().call()).extracting(Ref::getName).containsExactly("refs/tags/replacement-tag");
        assertThat(destination.getRepository().resolve("refs/heads/replacement")).isEqualTo(replacement);
        assertThat(destination.getRepository().resolve("refs/tags/replacement-tag")).isEqualTo(replacement);
      }
      verify(gitHeadModifier).ensure(repository, "replacement");
    }
  }

  @Test
  public void shouldUseSourceHeadOnInitialSynchronization() throws Exception {
    try (Git source = createIndependentSource("zebra")) {
      source.branchCreate().setName("alpha").call();

      assertThat(callMirrorCommand(source.getRepository().getWorkTree().getAbsolutePath(), ACCEPT_ALL).getResult()).isEqualTo(OK);

      verify(gitHeadModifier).ensure(repository, "zebra");
    }
  }

  @Test
  public void shouldFollowSourceHeadWithoutRefUpdates() throws Exception {
    callMirrorCommand();
    reset(gitHeadModifier);
    reset(storeProvider);
    ObjectId oldDefault;
    try (Git source = Git.open(repositoryDirectory)) {
      oldDefault = source.getRepository().resolve("refs/heads/master");
      source.getRepository().updateRef(Constants.HEAD).link("refs/heads/test-branch");
    }

    assertThat(callUpdate(ACCEPT_ALL).getResult()).isEqualTo(OK);

    verify(gitHeadModifier).ensure(repository, "test-branch");
    verify(storeProvider).setDefaultBranch(repository, "test-branch");
    try (Git destination = Git.open(clone)) {
      assertThat(destination.getRepository().resolve("refs/heads/master")).isEqualTo(oldDefault);
    }
  }

  @Test
  public void shouldFollowSourceHeadWithNewBranchAndKeepFormerDefault() throws Exception {
    callMirrorCommand();
    reset(gitHeadModifier);
    reset(storeProvider);
    ObjectId oldDefault;
    ObjectId newDefault;
    try (Git source = Git.open(repositoryDirectory)) {
      oldDefault = source.getRepository().resolve("refs/heads/master");
      source.checkout().setCreateBranch(true).setName("new-default").call();
      newDefault = source.commit().setAllowEmpty(true).setMessage("Update source default")
        .setAuthor("Mirror Test", "mirror@example.com").setCommitter("Mirror Test", "mirror@example.com").call().getId();
    }

    assertThat(callUpdate(ACCEPT_ALL).getResult()).isEqualTo(OK);

    verify(gitHeadModifier).ensure(repository, "new-default");
    verify(storeProvider).setDefaultBranch(repository, "new-default");
    try (Git destination = Git.open(clone)) {
      assertThat(destination.getRepository().resolve("refs/heads/master")).isEqualTo(oldDefault);
      assertThat(destination.getRepository().resolve("refs/heads/new-default")).isEqualTo(newDefault);
    }
  }

  @Test
  public void shouldKeepExistingDefaultWhenSourceHeadIsDetached() throws Exception {
    callMirrorCommand();
    reset(gitHeadModifier);
    reset(storeProvider);
    try (Git source = Git.open(repositoryDirectory)) {
      source.checkout().setName(source.getRepository().resolve("refs/heads/test-branch").name()).call();
    }

    assertThat(callUpdate(ACCEPT_ALL).getResult()).isEqualTo(OK);

    verify(gitHeadModifier, never()).ensure(any(), any());
    verify(storeProvider, never()).setDefaultBranch(any(), any());
    try (Git destination = Git.open(clone)) {
      assertThat(destination.getRepository().getFullBranch()).isEqualTo("refs/heads/master");
    }
  }

  @Test
  public void shouldPreserveDestinationWhenSwitchingToEmptySource() throws Exception {
    callMirrorCommand();
    Collection<String> previousRefs = gatherMirroredRefIds();
    reset(gitHeadModifier);
    reset(storeProvider);
    try (Git source = Git.init().setDirectory(tempFolder.newFolder()).setBare(true).call()) {
      assertThrows(IllegalStateException.class, () -> callUpdate(r -> r.setSourceUrl(source.getRepository().getDirectory().getAbsolutePath())));
    }

    assertThat(gatherMirroredRefIds()).containsExactlyInAnyOrderElementsOf(previousRefs);
    verify(gitHeadModifier, never()).ensure(any(), any());
    verify(storeProvider, never()).setDefaultBranch(any(), any());
  }

  @Test
  public void shouldPreserveDestinationWhenReplacementBranchesAreAllRejected() throws Exception {
    callMirrorCommand();
    Collection<String> previousRefs = gatherMirroredRefIds();
    reset(gitHeadModifier);
    reset(storeProvider);

    try (Git source = createIndependentSource("replacement")) {
      assertThrows(IllegalStateException.class, () -> callUpdate(r -> {
        r.setSourceUrl(source.getRepository().getWorkTree().getAbsolutePath());
        r.setFilter(new MirrorFilter() {
          @Override
          public Filter getFilter(FilterContext context) {
            return new Filter() {
              @Override
              public Result acceptBranch(BranchUpdate branch) {
                return branch.getBranchName().equals("replacement") ? Result.reject("excluded") : Result.accept();
              }
            };
          }
        });
      }));
    }

    assertThat(gatherMirroredRefIds()).containsExactlyInAnyOrderElementsOf(previousRefs);
    verify(gitHeadModifier, never()).ensure(any(), any());
    verify(storeProvider, never()).setDefaultBranch(any(), any());
  }

  @Test
  public void shouldKeepExistingDefaultWhenSourceHeadIsRejected() throws Exception {
    callMirrorCommand();
    reset(gitHeadModifier);
    try (Git source = Git.open(repositoryDirectory)) {
      source.checkout().setCreateBranch(true).setName("rejected-default").call();
    }

    MirrorCommandResult result = callUpdate(r -> r.setFilter(new MirrorFilter() {
      @Override
      public Filter getFilter(FilterContext context) {
        return new Filter() {
          @Override
          public Result acceptBranch(BranchUpdate branch) {
            return branch.getBranchName().equals("rejected-default") ? Result.reject("excluded") : Result.accept();
          }
        };
      }
    }));

    assertThat(result.getResult()).isEqualTo(REJECTED_UPDATES);
    try (Git destination = Git.open(clone)) {
      assertThat(findBranch(destination, "master")).isPresent();
      assertThat(findBranch(destination, "rejected-default")).isEmpty();
    }
    verify(gitHeadModifier, never()).ensure(any(), eq("rejected-default"));
  }

  @Test
  public void shouldKeepDestinationUnchangedWhenNewSourceCannotBeFetched() throws IOException {
    callMirrorCommand();
    Collection<String> previousRefs = gatherMirroredRefIds();
    reset(gitHeadModifier);

    MirrorCommandResult result = callUpdate(r -> r.setSourceUrl(new File(tempFolder.getRoot(), "missing-source").getAbsolutePath()));

    assertThat(result.getResult()).isEqualTo(FAILED);
    assertThat(gatherMirroredRefIds()).containsExactlyInAnyOrderElementsOf(previousRefs);
    verify(gitHeadModifier, never()).ensure(any(), any());
  }

  @Test
  public void shouldUpdateMirrorWithNewBranch() throws IOException, GitAPIException {
    callMirrorCommand();

    try (Git existingClone = Git.open(repositoryDirectory)) {
      existingClone.branchCreate().setName("added-branch").call();
    }

    MirrorCommandResult result = callUpdate(ACCEPT_ALL);

    assertThat(result.getResult()).isEqualTo(OK);
    assertThat(result.getLog()).containsExactly(
      "Branches:",
      "- 000000000..fcd0ef183 added-branch (new)",
      "Checking for LFS files"
    );

    try (Git updatedMirror = Git.open(clone)) {
      Optional<Ref> addedBranch = findBranch(updatedMirror, "added-branch");
      assertThat(addedBranch).isPresent();
    }
  }

  @Test
  public void shouldUpdateMirrorWithForcedBranch() throws IOException, GitAPIException {
    callMirrorCommand();

    try (Git existingClone = Git.open(repositoryDirectory)) {
      existingClone.branchCreate().setStartPoint("9e93d8631675a89615fac56b09209686146ff3c0").setName("test-branch").setForce(true).call();
    }

    MirrorCommandResult result = callUpdate(ACCEPT_ALL);

    assertThat(result.getResult()).isEqualTo(OK);
    assertThat(result.getLog()).containsExactly(
      "Branches:",
      "- 3f76a12f0..9e93d8631 test-branch (forced)",
      "Checking for LFS files"
    );

    try (Git updatedMirror = Git.open(clone)) {
      Optional<Ref> updatedBranch = findBranch(updatedMirror, "test-branch");
      assertThat(updatedBranch).hasValueSatisfying(ref -> assertThat(ref.getObjectId().getName()).isEqualTo("9e93d8631675a89615fac56b09209686146ff3c0"));
    }
  }

  @Test
  public void shouldUpdateMirrorWithDeletedBranch() throws IOException, GitAPIException {
    callMirrorCommand();

    try (Git existingClone = Git.open(repositoryDirectory)) {
      existingClone.branchDelete().setBranchNames("test-branch").setForce(true).call();
    }

    MirrorCommandResult result = callUpdate(ACCEPT_ALL);

    assertThat(result.getResult()).isEqualTo(OK);
    assertThat(result.getLog()).containsExactly(
      "Branches:",
      "- 3f76a12f0..000000000 test-branch (deleted)",
      "Checking for LFS files"
    );

    try (Git updatedMirror = Git.open(clone)) {
      Optional<Ref> deletedBranch = findBranch(updatedMirror, "test-branch");
      assertThat(deletedBranch).isNotPresent();
    }
  }

  @Test
  public void shouldUpdateMirrorWithNewTag() throws IOException, GitAPIException {
    callMirrorCommand();

    try (Git existingClone = Git.open(repositoryDirectory)) {
      RevObject revObject = getRevObject(existingClone, "9e93d8631675a89615fac56b09209686146ff3c0");
      existingClone.tag().setName("added-tag").setAnnotated(false).setObjectId(revObject).call();
    }

    MirrorCommandResult result = callUpdate(ACCEPT_ALL);

    assertThat(result.getResult()).isEqualTo(OK);
    assertThat(result.getLog()).containsExactly(
      "Tags:",
      "- 000000000..9e93d8631 added-tag (new)",
      "Checking for LFS files"
    );

    try (Git updatedMirror = Git.open(clone)) {
      Optional<Ref> addedTag = findTag(updatedMirror, "added-tag");
      assertThat(addedTag).hasValueSatisfying(ref -> assertThat(ref.getObjectId().getName()).isEqualTo("9e93d8631675a89615fac56b09209686146ff3c0"));
    }
  }

  @Test
  public void shouldUpdateMirrorWithChangedTag() throws IOException, GitAPIException {
    callMirrorCommand();

    try (Git existingClone = Git.open(repositoryDirectory)) {
      RevObject revObject = getRevObject(existingClone, "9e93d8631675a89615fac56b09209686146ff3c0");
      existingClone.tag().setName("test-tag").setObjectId(revObject).setForceUpdate(true).setAnnotated(false).call();
    }

    MirrorCommandResult result = callUpdate(ACCEPT_ALL);

    assertThat(result.getResult()).isEqualTo(OK);
    assertThat(result.getLog()).containsExactly(
      "Tags:",
      "- 86a6645ec..9e93d8631 test-tag (forced)",
      "Checking for LFS files"
    );

    try (Git updatedMirror = Git.open(clone)) {
      Optional<Ref> updatedTag = findTag(updatedMirror, "test-tag");
      assertThat(updatedTag).hasValueSatisfying(ref -> assertThat(ref.getObjectId().getName()).isEqualTo("9e93d8631675a89615fac56b09209686146ff3c0"));
    }
  }

  @Test
  public void shouldUpdateMirrorWithDeletedTag() throws IOException, GitAPIException {
    callMirrorCommand();

    try (Git existingClone = Git.open(repositoryDirectory)) {
      existingClone.tagDelete().setTags("test-tag").call();
    }

    MirrorCommandResult result = callUpdate(ACCEPT_ALL);

    assertThat(result.getResult()).isEqualTo(OK);
    assertThat(result.getLog()).containsExactly(
      "Tags:",
      "- 86a6645ec..000000000 test-tag (deleted)",
      "Checking for LFS files"
    );

    try (Git updatedMirror = Git.open(clone)) {
      Optional<Ref> deletedTag = findTag(updatedMirror, "test-tag");
      assertThat(deletedTag).isNotPresent();
    }
  }

  @Test
  public void shouldRemoveUnchangedRefsWhenFilterChanges() throws IOException, GitAPIException {
    callMirrorCommand();

    MirrorCommandResult result = callUpdate(this::removeTestRefs);

    assertThat(result.getResult()).isEqualTo(OK);
    assertThat(result.getLog()).anyMatch(line -> line.contains("test-branch (deleted)"));
    assertThat(result.getLog()).anyMatch(line -> line.contains("test-tag (deleted)"));
    try (Git mirror = Git.open(clone)) {
      assertThat(findBranch(mirror, "test-branch")).isEmpty();
      assertThat(findTag(mirror, "test-tag")).isEmpty();
      assertThat(findBranch(mirror, "master")).isPresent();
    }
    MirrorCommandResult repeated = callUpdate(this::removeTestRefs);
    assertThat(repeated.getResult()).isEqualTo(OK);
    assertThat(repeated.getLog()).noneMatch(line -> line.contains("(deleted)"));
  }

  @Test
  public void shouldRemoveChangedRefsWhenFilterRequestsRemoval() throws IOException, GitAPIException {
    callMirrorCommand();
    try (Git source = Git.open(repositoryDirectory)) {
      source.branchCreate().setName("test-branch").setStartPoint("9e93d8631675a89615fac56b09209686146ff3c0").setForce(true).call();
      source.tag().setName("test-tag").setObjectId(getRevObject(source, "9e93d8631675a89615fac56b09209686146ff3c0"))
        .setAnnotated(false).setForceUpdate(true).call();
    }

    MirrorCommandResult result = callUpdate(r -> removeTestRefs(r, "excluded by name"));

    assertThat(result.getResult()).isEqualTo(OK);
    assertThat(result.getLog()).anyMatch(line -> line.contains("test-branch (deleted: excluded by name)"));
    assertThat(result.getLog()).anyMatch(line -> line.contains("test-tag (deleted: excluded by name)"));

    try (Git mirror = Git.open(clone)) {
      assertThat(findBranch(mirror, "test-branch")).isEmpty();
      assertThat(findTag(mirror, "test-tag")).isEmpty();
    }
  }

  @Test
  public void shouldNotCreateRefsExcludedByRemovalResult() throws IOException, GitAPIException {
    MirrorCommandResult result = callMirrorCommand(repositoryDirectory.getAbsolutePath(), this::removeTestRefs);

    assertThat(result.getResult()).isEqualTo(OK);
    assertThat(result.getLog()).anyMatch(line -> line.contains("test-branch (skipped)"));
    assertThat(result.getLog()).anyMatch(line -> line.contains("test-tag (skipped)"));

    try (Git mirror = Git.open(clone)) {
      assertThat(findBranch(mirror, "test-branch")).isEmpty();
      assertThat(findTag(mirror, "test-tag")).isEmpty();
      assertThat(findBranch(mirror, "master")).isPresent();
    }
  }

  @Test
  public void shouldLogCustomRemovalReasonForNewRefs() throws IOException, GitAPIException {
    MirrorCommandResult result = callMirrorCommand(repositoryDirectory.getAbsolutePath(),
      r -> removeTestRefs(r, "does not match configured patterns"));

    assertThat(result.getResult()).isEqualTo(OK);
    assertThat(result.getLog()).contains(
      "- 000000000..3f76a12f0 test-branch (skipped: does not match configured patterns)",
      "- 000000000..86a6645ec test-tag (skipped: does not match configured patterns)"
    );
    try (Git mirror = Git.open(clone)) {
      assertThat(findBranch(mirror, "test-branch")).isEmpty();
      assertThat(findTag(mirror, "test-tag")).isEmpty();
    }
  }

  @Test
  public void shouldLogCustomRemovalReasonForUnchangedRefs() throws IOException, GitAPIException {
    callMirrorCommand();

    MirrorCommandResult result = callUpdate(r -> removeTestRefs(r, "excluded by name"));

    assertThat(result.getResult()).isEqualTo(OK);
    assertThat(result.getLog()).contains(
      "- 3f76a12f0..3f76a12f0 test-branch (deleted: excluded by name)",
      "- 86a6645ec..86a6645ec test-tag (deleted: excluded by name)"
    );
    try (Git mirror = Git.open(clone)) {
      assertThat(findBranch(mirror, "test-branch")).isEmpty();
      assertThat(findTag(mirror, "test-tag")).isEmpty();
    }
  }

  @Test
  public void shouldPreserveDestinationOnlyRefsWhenRejected() throws IOException, GitAPIException {
    callMirrorCommand();
    try (Git mirror = Git.open(clone)) {
      mirror.branchCreate().setName("local-work").call();
      mirror.tag().setName("local-tag").setAnnotated(false).call();
    }

    callUpdate(REJECT_ALL);

    try (Git mirror = Git.open(clone)) {
      assertThat(findBranch(mirror, "local-work")).isPresent();
      assertThat(findTag(mirror, "local-tag")).isPresent();
    }
  }

  @Test
  public void shouldExposeCurrentRevisionsForUnchangedRefs() {
    callMirrorCommand();

    Updates updates = callMirrorAndCollectUpdates();

    assertThat(updates.branchUpdates).isNotEmpty().allSatisfy(update -> {
      assertThat(update.getUpdateType()).isEmpty();
      assertThat(update.getNewRevision()).isPresent().isEqualTo(update.getOldRevision());
      assertThat(update.getChangeset()).isPresent();
      assertThat(update.isForcedUpdate()).isFalse();
    });
    assertThat(updates.tagUpdates).isNotEmpty().allSatisfy(update -> {
      assertThat(update.getUpdateType()).isEmpty();
      assertThat(update.getNewRevision()).isPresent().isEqualTo(update.getOldRevision());
      assertThat(update.getTag()).isPresent();
    });
  }

  @Test
  public void shouldSelectSurvivingBranchWhenFilterRemovesDefaultBranch() {
    callMirrorCommand();
    reset(storeProvider);

    assertThat(callUpdate(r -> removeBranches(r, "master")).getResult()).isEqualTo(OK);

    verify(storeProvider).setDefaultBranch(eq(repository), not(eq("master")));
  }

  @Test
  public void shouldRefuseRemovalOfAllExistingBranches() throws IOException {
    callMirrorCommand();

    assertThrows(IllegalStateException.class, () -> callUpdate(r -> removeBranches(r)));

    try (Repository mirror = GitUtil.open(clone)) {
      assertThat(mirror.exactRef("refs/heads/master")).isNotNull();
      assertThat(mirror.exactRef("refs/heads/test-branch")).isNotNull();
    }
  }

  private void removeBranches(MirrorCommandRequest request, String... names) {
    request.setFilter(new MirrorFilter() {
      @Override
      public Filter getFilter(FilterContext context) {
        return new Filter() {
          @Override
          public Result acceptBranch(BranchUpdate branch) {
            return (names.length == 0 || Arrays.asList(names).contains(branch.getBranchName())) ? Result.remove() : Result.accept();
          }
        };
      }
    });
  }

  private void removeTestRefs(MirrorCommandRequest request) {
    removeTestRefs(request, null);
  }

  private void removeTestRefs(MirrorCommandRequest request, String reason) {
    request.setFilter(new MirrorFilter() {
      @Override
      public Filter getFilter(FilterContext context) {
        return new Filter() {
          @Override
          public Result acceptBranch(BranchUpdate branch) {
            return "test-branch".equals(branch.getBranchName()) ? Result.remove(reason) : Result.accept();
          }

          @Override
          public Result acceptTag(TagUpdate tag) {
            return "test-tag".equals(tag.getTagName()) ? Result.remove(reason) : Result.accept();
          }
        };
      }
    });
  }

  @Test
  public void shouldRevertRejectedAddedBranch() throws IOException, GitAPIException {
    callMirrorCommand();

    try (Git existingClone = Git.open(repositoryDirectory)) {
      existingClone.branchCreate().setName("added-branch").call();
    }

    MirrorCommandResult result = callUpdate(REJECT_ALL);

    assertThat(result.getResult()).isEqualTo(REJECTED_UPDATES);
    assertThat(result.getLog()).containsExactly(
      "Branches:",
      "- 000000000..fcd0ef183 added-branch (update rejected)",
      "Checking for LFS files",
      "No effective changes detected"
    );

    try (Git updatedMirror = Git.open(clone)) {
      Optional<Ref> rejectedBranch = findBranch(updatedMirror, "added-branch");
      assertThat(rejectedBranch).isNotPresent();
    }
  }

  @Test
  public void shouldRevertRejectedChangedBranch() throws IOException, GitAPIException {
    callMirrorCommand();

    try (Git existingClone = Git.open(repositoryDirectory)) {
      existingClone.branchCreate().setStartPoint("9e93d8631675a89615fac56b09209686146ff3c0").setName("test-branch").setForce(true).call();
    }

    MirrorCommandResult result = callUpdate(r -> r.setFilter(new DenyAllWithReasonMirrorFilter("no valid signature")));

    assertThat(result.getResult()).isEqualTo(REJECTED_UPDATES);
    assertThat(result.getLog()).containsExactly(
      "Branches:",
      "- 3f76a12f0..9e93d8631 test-branch (update rejected: no valid signature)",
      "Checking for LFS files",
      "No effective changes detected"
    );

    try (Git updatedMirror = Git.open(clone)) {
      Optional<Ref> rejectedBranch = findBranch(updatedMirror, "test-branch");
      assertThat(rejectedBranch).get().extracting("objectId.name").hasToString("3f76a12f08a6ba0dc988c68b7f0b2cd190efc3c4");
    }
  }

  @Test
  public void shouldRevertRejectedDeletedBranch() throws IOException, GitAPIException {
    callMirrorCommand();

    try (Git existingClone = Git.open(repositoryDirectory)) {
      existingClone.branchDelete().setBranchNames("test-branch").setForce(true).call();
    }

    MirrorCommandResult result = callUpdate(REJECT_ALL);

    assertThat(result.getResult()).isEqualTo(REJECTED_UPDATES);
    assertThat(result.getLog()).containsExactly(
      "Branches:",
      "- 3f76a12f0..000000000 test-branch (update rejected)",
      "Checking for LFS files",
      "No effective changes detected"
    );

    try (Git updatedMirror = Git.open(clone)) {
      Optional<Ref> rejectedBranch = findBranch(updatedMirror, "test-branch");
      assertThat(rejectedBranch).get().extracting("objectId.name").hasToString("3f76a12f08a6ba0dc988c68b7f0b2cd190efc3c4");
    }
  }

  @Test
  public void shouldRevertRejectedNewTag() throws IOException, GitAPIException {
    callMirrorCommand();

    try (Git existingClone = Git.open(repositoryDirectory)) {
      RevObject revObject = getRevObject(existingClone, "9e93d8631675a89615fac56b09209686146ff3c0");
      existingClone.tag().setName("added-tag").setAnnotated(false).setObjectId(revObject).call();
    }

    MirrorCommandResult result = callUpdate(REJECT_ALL);

    assertThat(result.getResult()).isEqualTo(REJECTED_UPDATES);
    assertThat(result.getLog()).containsExactly(
      "Tags:",
      "- 000000000..9e93d8631 added-tag (update rejected)",
      "Checking for LFS files",
      "No effective changes detected"
    );

    try (Git updatedMirror = Git.open(clone)) {
      Optional<Ref> rejectedTag = findTag(updatedMirror, "added-tag");
      assertThat(rejectedTag).isNotPresent();
    }
  }

  @Test
  public void shouldRevertRejectedChangedTag() throws IOException, GitAPIException {
    callMirrorCommand();

    try (Git existingClone = Git.open(repositoryDirectory)) {
      RevObject revObject = getRevObject(existingClone, "9e93d8631675a89615fac56b09209686146ff3c0");
      existingClone.tag().setName("test-tag").setObjectId(revObject).setForceUpdate(true).setAnnotated(false).call();
    }

    MirrorCommandResult result = callUpdate(REJECT_ALL);

    assertThat(result.getResult()).isEqualTo(REJECTED_UPDATES);
    assertThat(result.getLog()).containsExactly(
      "Tags:",
      "- 86a6645ec..9e93d8631 test-tag (update rejected)",
      "Checking for LFS files",
      "No effective changes detected"
    );

    try (Git updatedMirror = Git.open(clone)) {
      Optional<Ref> rejectedTag = findTag(updatedMirror, "test-tag");
      assertThat(rejectedTag).hasValueSatisfying(ref -> assertThat(ref.getObjectId().getName()).isEqualTo("86a6645eceefe8b9a247db5eb16e3d89a7e6e6d1"));
    }
  }

  @Test
  public void shouldRevertRejectedDeletedTag() throws IOException, GitAPIException {
    callMirrorCommand();

    try (Git existingClone = Git.open(repositoryDirectory)) {
      existingClone.tagDelete().setTags("test-tag").call();
    }

    MirrorCommandResult result = callUpdate(REJECT_ALL);

    assertThat(result.getResult()).isEqualTo(REJECTED_UPDATES);
    assertThat(result.getLog()).containsExactly(
      "Tags:",
      "- 86a6645ec..000000000 test-tag (update rejected)",
      "Checking for LFS files",
      "No effective changes detected"
    );

    try (Git updatedMirror = Git.open(clone)) {
      Optional<Ref> rejectedTag = findTag(updatedMirror, "test-tag");
      assertThat(rejectedTag).hasValueSatisfying(ref -> assertThat(ref.getObjectId().getName()).isEqualTo("86a6645eceefe8b9a247db5eb16e3d89a7e6e6d1"));
    }
  }

  @Test
  public void shouldRejectWithCustomMessage() throws IOException, GitAPIException {
    callMirrorCommand();

    try (Git existingClone = Git.open(repositoryDirectory)) {
      existingClone.tagDelete().setTags("test-tag").call();
    }

    MirrorCommandResult result = callUpdate(r -> r.setFilter(new DenyAllWithReasonMirrorFilter("thou shalt not pass")));

    assertThat(result.getResult()).isEqualTo(REJECTED_UPDATES);
    assertThat(result.getLog()).containsExactly(
      "Tags:",
      "- 86a6645ec..000000000 test-tag (update rejected: thou shalt not pass)",
      "Checking for LFS files",
      "No effective changes detected"
    );
  }

  @Test
  public void shouldLogExceptionsFromFilter() throws IOException, GitAPIException {
    callMirrorCommand();

    try (Git existingClone = Git.open(repositoryDirectory)) {
      existingClone.tagDelete().setTags("test-tag").call();
    }

    MirrorCommandResult result = callUpdate(r -> r.setFilter(new ErroneousMirrorFilterThrowingExceptions()));

    assertThat(result.getResult()).isEqualTo(REJECTED_UPDATES);
    assertThat(result.getLog()).contains(
      "! got error checking filter for update: this tag creates an exception",
      "Tags:",
      "- 86a6645ec..000000000 test-tag (update rejected: exception in filter)",
      "Checking for LFS files",
      "No effective changes detected"
    );
  }

  @Test
  public void shouldMarkForcedBranchUpdate() throws IOException, GitAPIException {
    callMirrorCommand();

    try (Git existingClone = Git.open(repositoryDirectory)) {
      existingClone.branchCreate().setStartPoint("9e93d8631675a89615fac56b09209686146ff3c0").setName("test-branch").setForce(true).call();
    }

    InvocationCheck filterInvokedCheck = mock(InvocationCheck.class);

    callUpdate(r -> r.setFilter(new MirrorFilter() {
      @Override
      public Filter getFilter(FilterContext context) {
        filterInvokedCheck.invoked();
        context.getBranchUpdates().stream().filter(update -> update.getUpdateType().isPresent()).forEach(branchUpdate -> {
          assertThat(branchUpdate.getBranchName()).isEqualTo("test-branch");
          assertThat(branchUpdate.isForcedUpdate()).isTrue();
        });
        return MirrorFilter.super.getFilter(context);
      }
    }));

    verify(filterInvokedCheck).invoked();
  }

  @Test
  public void shouldNotMarkFastForwardBranchUpdateAsForced() throws IOException, GitAPIException {
    callMirrorCommand();

    try (Git existingClone = Git.open(repositoryDirectory)) {
      existingClone.branchCreate().setStartPoint("d81ad6c63d7e2162308d69637b339dedd1d9201c").setName("master").setForce(true).call();
    }

    InvocationCheck filterInvokedCheck = mock(InvocationCheck.class);

    callUpdate(r -> r.setFilter(new MirrorFilter() {
      @Override
      public Filter getFilter(FilterContext context) {
        filterInvokedCheck.invoked();
        context.getBranchUpdates().stream().filter(update -> update.getUpdateType().isPresent()).forEach(branchUpdate -> {
          assertThat(branchUpdate.getBranchName()).isEqualTo("master");
          assertThat(branchUpdate.isForcedUpdate()).isFalse();
        });
        return MirrorFilter.super.getFilter(context);
      }
    }));

    verify(filterInvokedCheck).invoked();
  }

  @Test
  public void shouldFollowSourceHeadOverHttpWithoutRefUpdates() throws Exception {
    assertSourceHeadIsFollowedOverHttp(false, false);
  }

  @Test
  public void shouldFollowSourceHeadOverHttpWithRefUpdates() throws Exception {
    assertSourceHeadIsFollowedOverHttp(true, false);
  }

  @Test
  public void shouldFollowSourceHeadOverHttpWithRejectedRefUpdates() throws Exception {
    assertSourceHeadIsFollowedOverHttp(true, true);
  }

  private void assertSourceHeadIsFollowedOverHttp(boolean updateBranch, boolean rejectUpdate) throws Exception {
    useRealHeadModifier();
    try (Git source = Git.open(repositoryDirectory)) {
      SimpleHttpServer server = new SimpleHttpServer(source.getRepository());
      server.start();
      try {
        Consumer<MirrorCommandRequest> credentials = createCredential(AppServer.username, AppServer.password);
        String url = server.getUri().toASCIIString();
        assertThat(callMirrorCommand(url, credentials).getResult()).isEqualTo(OK);
        ObjectId originalTip = source.getRepository().resolve("refs/heads/test-branch");
        source.checkout().setName("test-branch").call();
        if (updateBranch) {
          source.commit().setAllowEmpty(true).setMessage("Advance source default")
            .setAuthor("Mirror Test", "mirror@example.com").setCommitter("Mirror Test", "mirror@example.com").call();
        }

        MirrorCommandResult result = callUpdate(request -> {
          request.setSourceUrl(url);
          credentials.accept(request);
          if (rejectUpdate) {
            REJECT_ALL.accept(request);
          }
        });

        assertThat(result.getResult()).isEqualTo(rejectUpdate ? REJECTED_UPDATES : OK);
        verify(storeProvider).setDefaultBranch(repository, "test-branch");
        try (Git destination = Git.open(clone)) {
          assertThat(destination.getRepository().getFullBranch()).isEqualTo("refs/heads/test-branch");
          assertThat(destination.getRepository().resolve("refs/heads/test-branch"))
            .isEqualTo(rejectUpdate ? originalTip : source.getRepository().resolve("refs/heads/test-branch"));
          assertThat(destination.getRepository().resolve("refs/heads/master"))
            .isEqualTo(source.getRepository().resolve("refs/heads/master"));
        }
      } finally {
        server.stop();
      }
    }
  }

  @Test
  public void shouldKeepExistingDefaultWhenHttpSourceHeadIsMissing() throws Exception {
    useRealHeadModifier();
    try (Git source = Git.open(repositoryDirectory)) {
      SimpleHttpServer server = new SimpleHttpServer(source.getRepository());
      server.start();
      try {
        Consumer<MirrorCommandRequest> credentials = createCredential(AppServer.username, AppServer.password);
        String url = server.getUri().toASCIIString();
        assertThat(callMirrorCommand(url, credentials).getResult()).isEqualTo(OK);
        reset(storeProvider);
        source.getRepository().updateRef(Constants.HEAD).link("refs/heads/missing");

        assertThat(callUpdate(request -> {
          request.setSourceUrl(url);
          credentials.accept(request);
        }).getResult()).isEqualTo(OK);

        verify(storeProvider, never()).setDefaultBranch(any(), any());
        try (Git destination = Git.open(clone)) {
          assertThat(destination.getRepository().getFullBranch()).isEqualTo("refs/heads/master");
        }
      } finally {
        server.stop();
      }
    }
  }

  private void useRealHeadModifier() {
    GitRepositoryHandler handler = mock(GitRepositoryHandler.class);
    when(handler.getDirectory(repository.getId())).thenReturn(clone);
    GitHeadModifier modifier = new GitHeadModifier(handler);
    doAnswer(invocation -> modifier.ensure(invocation.getArgument(0), invocation.getArgument(1)))
      .when(gitHeadModifier).ensure(any(), any());
  }

  @Test
  public void shouldKeepExistingDefaultWhenHttpSourceHeadIsExcluded() throws Exception {
    useRealHeadModifier();
    try (Git source = Git.open(repositoryDirectory)) {
      SimpleHttpServer server = new SimpleHttpServer(source.getRepository());
      server.start();
      try {
        Consumer<MirrorCommandRequest> credentials = createCredential(AppServer.username, AppServer.password);
        String url = server.getUri().toASCIIString();
        assertThat(callMirrorCommand(url, credentials).getResult()).isEqualTo(OK);
        source.checkout().setName("test-branch").call();

        MirrorCommandResult result = callUpdate(request -> {
          request.setSourceUrl(url);
          credentials.accept(request);
          request.setFilter(new MirrorFilter() {
            @Override
            public Filter getFilter(FilterContext context) {
              return new Filter() {
                @Override
                public Result acceptBranch(BranchUpdate branch) {
                  return "test-branch".equals(branch.getBranchName()) ? Result.remove() : Result.accept();
                }
              };
            }
          });
        });

        assertThat(result.getResult()).isEqualTo(OK);
        verify(storeProvider, never()).setDefaultBranch(repository, "test-branch");
        try (Git destination = Git.open(clone)) {
          assertThat(destination.getRepository().getFullBranch()).isEqualTo("refs/heads/master");
          assertThat(destination.getRepository().resolve("refs/heads/test-branch")).isNull();
        }
      } finally {
        server.stop();
      }
    }
  }

  @Test
  public void shouldNotPublishWhenSourceHeadLookupFails() throws Exception {
    try (Git source = Git.open(repositoryDirectory)) {
      SimpleHttpServer server = new SimpleHttpServer(source.getRepository());
      server.start();
      try {
        Consumer<MirrorCommandRequest> credentials = createCredential(AppServer.username, AppServer.password);
        String url = server.getUri().toASCIIString();
        assertThat(callMirrorCommand(url, credentials).getResult()).isEqualTo(OK);
        Collection<String> originalRefs = gatherMirroredRefIds();
        reset(gitHeadModifier, storeProvider);
        source.checkout().setName("test-branch").call();
        source.commit().setAllowEmpty(true).setMessage("Unpublished change")
          .setAuthor("Mirror Test", "mirror@example.com").setCommitter("Mirror Test", "mirror@example.com").call();

        MirrorCommandResult result = callUpdate(request -> {
          request.setSourceUrl(url);
          credentials.accept(request);
          request.setFilter(new MirrorFilter() {
            @Override
            public Filter getFilter(FilterContext context) {
              try {
                server.stop();
              } catch (Exception e) {
                throw new AssertionError(e);
              }
              return MirrorFilter.super.getFilter(context);
            }
          });
        });

        assertThat(result.getResult()).isEqualTo(FAILED);
        assertThat(gatherMirroredRefIds()).containsExactlyInAnyOrderElementsOf(originalRefs);
        verify(gitHeadModifier, never()).ensure(any(), any());
        verify(storeProvider, never()).setDefaultBranch(any(), any());
      } finally {
        server.stop();
      }
    }
  }

  @Test
  public void shouldUseCredentials() throws Exception {
    SimpleHttpServer simpleHttpServer = new SimpleHttpServer(Git.open(repositoryDirectory).getRepository());
    simpleHttpServer.start();

    try {
      MirrorCommandResult result =
        callMirrorCommand(
          simpleHttpServer.getUri().toASCIIString(),
          createCredential(AppServer.username, AppServer.password));

      assertThat(result.getResult()).isEqualTo(OK);
      assertThat(result.getLog()).contains("Branches:")
        .contains("- 000000000..fcd0ef183 master (new)")
        .contains("- 000000000..3f76a12f0 test-branch (new)")
        .contains("Tags:")
        .contains("- 000000000..86a6645ec test-tag (new)");
    } finally {
      simpleHttpServer.stop();
    }
  }

  @Test
  public void shouldReportProxyTunnelRefusalInMirrorLog() throws Exception {
    HttpURLConnection connection = mock(HttpURLConnection.class);
    when(connection.getResponseCode()).thenThrow(new IOException(
      "Unable to tunnel through proxy. Proxy returns \"HTTP/1.1 403 Forbidden\""
    ));
    doReturn(connection).when(httpConnectionFactory).create(any(), any());

    MirrorCommandResult result = callMirrorCommand("https://source.example/git", ACCEPT_ALL);

    assertThat(result.getResult()).isEqualTo(FAILED);
    assertThat(result.getFailureReason()).isEqualTo(MirrorFailureReason.PROXY);
    assertThat(result.getLog()).contains("The proxy refused the HTTP(S) tunnel to the mirror source. Check the proxy settings and access rules.");
  }

  @Test
  public void shouldClassifyForbiddenResponseFromSourceAsAuthorizationFailure() throws Exception {
    HttpURLConnection connection = mock(HttpURLConnection.class);
    when(connection.getResponseCode()).thenReturn(403);
    doReturn(connection).when(httpConnectionFactory).create(any(), any());

    MirrorCommandResult result = callMirrorCommand("https://source.example/git", ACCEPT_ALL);

    assertThat(result.getFailureReason()).isEqualTo(MirrorFailureReason.AUTHORIZATION);
    assertThat(result.getLog()).noneMatch(line -> line.contains("proxy"));
  }

  @Test
  public void shouldFailWithIncorrectCredentials() throws Exception {
    SimpleHttpServer simpleHttpServer = new SimpleHttpServer(Git.open(repositoryDirectory).getRepository());
    simpleHttpServer.start();

    try {
      MirrorCommandResult result =
        callMirrorCommand(
          simpleHttpServer.getUri().toASCIIString(),
          createCredential("wrong", "credentials"));

      assertThat(result.getResult()).isEqualTo(FAILED);
      assertThat(result.getFailureReason()).isEqualTo(MirrorFailureReason.AUTHENTICATION);
    } finally {
      simpleHttpServer.stop();
    }
  }

  @Test
  public void shouldCreateUpdateObjectForCreatedTags() throws IOException, GitAPIException {
    try (Git updatedSource = Git.open(repositoryDirectory)) {
      RevObject revObject = getRevObject(updatedSource, "9e93d8631675a89615fac56b09209686146ff3c0");
      updatedSource.tag().setAnnotated(true).setName("42").setMessage("annotated tag").setObjectId(revObject).call();
    }

    List<MirrorFilter.TagUpdate> collectedTagUpdates = callMirrorAndCollectUpdates().tagUpdates;

    assertThat(collectedTagUpdates)
      .anySatisfy(update -> {
        assertThat(update.getUpdateType()).get().isEqualTo(MirrorFilter.UpdateType.CREATE);
        assertThat(update.getTagName()).isEqualTo("42");
        assertThat(update.getNewRevision()).get().isEqualTo("9e93d8631675a89615fac56b09209686146ff3c0");
        assertThat(update.getOldRevision()).isEmpty();
        assertThat(update.getTag()).get().extracting("name").isEqualTo("42");
        assertThat(update.getTag()).get().extracting("revision").isEqualTo("9e93d8631675a89615fac56b09209686146ff3c0");
      })
      .anySatisfy(tagUpdate -> {
        assertThat(tagUpdate.getUpdateType()).get().isEqualTo(MirrorFilter.UpdateType.CREATE);
        assertThat(tagUpdate.getTagName()).isEqualTo("test-tag");
        assertThat(tagUpdate.getNewRevision()).get().isEqualTo("86a6645eceefe8b9a247db5eb16e3d89a7e6e6d1");
        assertThat(tagUpdate.getOldRevision()).isEmpty();
        assertThat(tagUpdate.getTag()).get().extracting("name").isEqualTo("test-tag");
        assertThat(tagUpdate.getTag()).get().extracting("revision").isEqualTo("86a6645eceefe8b9a247db5eb16e3d89a7e6e6d1");
      });
  }

  @Test
  public void shouldCreateUpdateObjectForDeletedTags() throws IOException, GitAPIException {
    callMirrorCommand();

    try (Git updatedSource = Git.open(repositoryDirectory)) {
      updatedSource.tagDelete().setTags("test-tag").call();
    }

    List<MirrorFilter.TagUpdate> collectedTagUPdates = callMirrorAndCollectUpdates().tagUpdates;

    assertThat(collectedTagUPdates)
      .anySatisfy(update -> {
        assertThat(update.getUpdateType()).get().isEqualTo(MirrorFilter.UpdateType.DELETE);
        assertThat(update.getTagName()).isEqualTo("test-tag");
        assertThat(update.getNewRevision()).isEmpty();
        assertThat(update.getOldRevision()).get().isEqualTo("86a6645eceefe8b9a247db5eb16e3d89a7e6e6d1");
        assertThat(update.getTag()).isEmpty();
      });
  }

  @Test
  public void shouldCreateUpdateObjectForUpdatedTags() throws IOException, GitAPIException {
    callMirrorCommand();

    try (Git updatedSource = Git.open(repositoryDirectory)) {
      RevObject revObject = getRevObject(updatedSource, "9e93d8631675a89615fac56b09209686146ff3c0");
      updatedSource.tag().setName("test-tag").setObjectId(revObject).setForceUpdate(true).call();
    }

    List<MirrorFilter.TagUpdate> collectedTagUpdates = callMirrorAndCollectUpdates().tagUpdates;

    assertThat(collectedTagUpdates)
      .anySatisfy(update -> {
        assertThat(update.getUpdateType()).get().isEqualTo(MirrorFilter.UpdateType.UPDATE);
        assertThat(update.getTagName()).isEqualTo("test-tag");
        assertThat(update.getNewRevision()).get().isEqualTo("9e93d8631675a89615fac56b09209686146ff3c0");
        assertThat(update.getOldRevision()).get().isEqualTo("86a6645eceefe8b9a247db5eb16e3d89a7e6e6d1");
        assertThat(update.getTag()).get().extracting("name").isEqualTo("test-tag");
        assertThat(update.getTag()).get().extracting("revision").isEqualTo("9e93d8631675a89615fac56b09209686146ff3c0");
      });
  }

  @Test
  public void shouldCreateUpdateObjectForNewBranch() {
    List<MirrorFilter.BranchUpdate> collectedBranchUpdates = callMirrorAndCollectUpdates().branchUpdates;

    assertThat(collectedBranchUpdates)
      .anySatisfy(update -> {
        assertThat(update.getUpdateType()).get().isEqualTo(MirrorFilter.UpdateType.CREATE);
        assertThat(update.getBranchName()).isEqualTo("test-branch");
        assertThat(update.getNewRevision()).get().isEqualTo("3f76a12f08a6ba0dc988c68b7f0b2cd190efc3c4");
        assertThat(update.getOldRevision()).isEmpty();
        assertThat(update.getChangeset()).get().extracting("id").isEqualTo("3f76a12f08a6ba0dc988c68b7f0b2cd190efc3c4");
      });
  }

  @Test
  public void shouldCreateUpdateObjectForForcedUpdatedBranch() throws IOException, GitAPIException {
    callMirrorCommand();

    try (Git existingClone = Git.open(repositoryDirectory)) {
      existingClone.branchCreate().setStartPoint("9e93d8631675a89615fac56b09209686146ff3c0").setName("test-branch").setForce(true).call();
    }

    List<MirrorFilter.BranchUpdate> collectedBranchUpdates = callMirrorAndCollectUpdates().branchUpdates;

    assertThat(collectedBranchUpdates)
      .anySatisfy(update -> {
        assertThat(update.getUpdateType()).get().isEqualTo(MirrorFilter.UpdateType.UPDATE);
        assertThat(update.isForcedUpdate()).isTrue();
        assertThat(update.getBranchName()).isEqualTo("test-branch");
        assertThat(update.getNewRevision()).get().isEqualTo("9e93d8631675a89615fac56b09209686146ff3c0");
        assertThat(update.getOldRevision()).get().isEqualTo("3f76a12f08a6ba0dc988c68b7f0b2cd190efc3c4");
        assertThat(update.getChangeset()).get().extracting("id").isEqualTo("9e93d8631675a89615fac56b09209686146ff3c0");
      });
  }

  @Test
  public void shouldCreateUpdateObjectForFastForwardUpdatedBranch() throws IOException, GitAPIException {
    callMirrorCommand();

    try (Git existingClone = Git.open(repositoryDirectory)) {
      existingClone.branchCreate().setStartPoint("a8495c0335a13e6e432df90b3727fa91943189a7").setName("master").setForce(true).call();
    }

    List<MirrorFilter.BranchUpdate> collectedBranchUpdates = callMirrorAndCollectUpdates().branchUpdates;

    assertThat(collectedBranchUpdates)
      .anySatisfy(update -> {
        assertThat(update.getUpdateType()).get().isEqualTo(MirrorFilter.UpdateType.UPDATE);
        assertThat(update.isForcedUpdate()).isFalse();
        assertThat(update.getBranchName()).isEqualTo("master");
        assertThat(update.getNewRevision()).get().isEqualTo("a8495c0335a13e6e432df90b3727fa91943189a7");
        assertThat(update.getOldRevision()).get().isEqualTo("fcd0ef1831e4002ac43ea539f4094334c79ea9ec");
        assertThat(update.getChangeset()).get().extracting("id").isEqualTo("a8495c0335a13e6e432df90b3727fa91943189a7");
      });
  }

  @Test
  public void shouldCreateUpdateObjectForDeletedBranch() throws IOException, GitAPIException {
    callMirrorCommand();

    try (Git updatedSource = Git.open(repositoryDirectory)) {
      updatedSource.branchDelete().setBranchNames("test-branch").setForce(true).call();
    }

    List<MirrorFilter.BranchUpdate> collectedBranchUpdates = callMirrorAndCollectUpdates().branchUpdates;

    assertThat(collectedBranchUpdates)
      .anySatisfy(update -> {
        assertThat(update.getBranchName()).isEqualTo("test-branch");
        assertThat(update.getNewRevision()).isEmpty();
        assertThat(update.getOldRevision()).get().isEqualTo("3f76a12f08a6ba0dc988c68b7f0b2cd190efc3c4");
        assertThat(update.getChangeset()).isEmpty();
      });
  }

  @Test
  public void shouldSelectNewHeadIfOldHeadIsDeleted() throws IOException, GitAPIException {
    callMirrorCommand();
    reset(storeProvider);

    try (Git updatedSource = Git.open(repositoryDirectory)) {
      updatedSource.checkout().setName("test-branch").call();
      updatedSource.branchDelete().setBranchNames("master").setForce(true).call();
    }

    List<MirrorFilter.BranchUpdate> collectedBranchUpdates = callMirrorAndCollectUpdates().branchUpdates;

    assertThat(collectedBranchUpdates)
      .anySatisfy(update -> {
        assertThat(update.getBranchName()).isEqualTo("master");
        assertThat(update.getNewRevision()).isEmpty();
      });
    verify(storeProvider).setDefaultBranch(eq(repository), not(eq("master")));
  }

  @Test
  public void shouldCallLfsLoader() {
    callMirrorCommand();

    Collection<String> expectedInterestingRevisions = Arrays.asList(
      "a8495c0335a13e6e432df90b3727fa91943189a7",
      "d81ad6c63d7e2162308d69637b339dedd1d9201c",
      "2f95f02d9c568594d31e78464bd11a96c62e3f91",
      "91b99de908fcd04772798a31c308a64aea1a5523",
      "03ca33468c2094249973d0ca11b80243a20de368",
      "1fcebf45a215a43f0713a57b807d55e8387a6d70",
      "383b954b27e052db6880d57f1c860dc208795247",
      "35597e9e98fe53167266583848bfef985c2adb27",
      "3f76a12f08a6ba0dc988c68b7f0b2cd190efc3c4",
      "86a6645eceefe8b9a247db5eb16e3d89a7e6e6d1"
      // one revision is missing here ("fcd0ef1831e4002ac43ea539f4094334c79ea9ec"), because this is iterated twice, what is hard to test
    );

    org.mockito.ArgumentCaptor<Collection<ObjectId>> interestingRevisionsCaptor = forClass(Collection.class);
    org.mockito.ArgumentCaptor<Collection<ObjectId>> uninterestingRevisionsCaptor = forClass(Collection.class);

    verify(lfsLoader)
      .load(any(), any(), any(), any(), eq(repository), any(), interestingRevisionsCaptor.capture(), uninterestingRevisionsCaptor.capture());

    assertThat(interestingRevisionsCaptor.getValue())
      .extracting(ObjectId::getName)
      .containsAll(expectedInterestingRevisions);

    assertThat(uninterestingRevisionsCaptor.getValue()).isEmpty();
  }

  @Test
  public void shouldReportLfsLoadingProgress() {
    RecordingLogCallback progressCallback = new RecordingLogCallback();

    callMirrorCommand(repositoryDirectory.getAbsolutePath(), c -> c.setProgressCallback(progressCallback));

    assertThat(progressCallback.events)
      .containsSubsequence(
        "started:Loading LFS files:0",
        "finished"
      );
  }

  @Test
  public void shouldNotReportLfsLoadingProgressIfLfsIsIgnored() {
    RecordingLogCallback progressCallback = new RecordingLogCallback();

    callMirrorCommand(repositoryDirectory.getAbsolutePath(), c -> {
      c.setIgnoreLfs(true);
      c.setProgressCallback(progressCallback);
    });

    assertThat(progressCallback.events)
      .doesNotContain("started:Loading LFS files:0");
  }

  @Test
  public void shouldPassExistingRevisionsToLfsLoaderOnUpdate() throws IOException, GitAPIException {
    callMirrorCommand();
    reset(lfsLoader);

    try (Git existingClone = Git.open(repositoryDirectory)) {
      existingClone.branchCreate().setName("added-branch").call();
    }

    when(lfsLoader.gatherAllRefs(any())).thenReturn(List.of(
      ObjectId.fromString("fcd0ef1831e4002ac43ea539f4094334c79ea9ec"),
      ObjectId.fromString("3f76a12f08a6ba0dc988c68b7f0b2cd190efc3c4"),
      ObjectId.fromString("86a6645eceefe8b9a247db5eb16e3d89a7e6e6d1")
    ));

    callUpdate(ACCEPT_ALL);

    org.mockito.ArgumentCaptor<Collection<ObjectId>> uninterestingRevisionsCaptor = forClass(Collection.class);

    verify(lfsLoader)
      .load(any(), any(), any(), any(), eq(repository), any(), any(), uninterestingRevisionsCaptor.capture());

    assertThat(uninterestingRevisionsCaptor.getValue())
      .extracting(ObjectId::getName)
      .contains(
        "fcd0ef1831e4002ac43ea539f4094334c79ea9ec",
        "3f76a12f08a6ba0dc988c68b7f0b2cd190efc3c4",
        "86a6645eceefe8b9a247db5eb16e3d89a7e6e6d1"
      );
  }

  @Test
  public void shouldIgnoreExistingRevisionsForLfsLoaderOnUpdateWithLfsReload() throws IOException, GitAPIException {
    callMirrorCommand();
    reset(lfsLoader);

    try (Git existingClone = Git.open(repositoryDirectory)) {
      existingClone.branchCreate().setName("added-branch").call();
    }

    when(lfsLoader.gatherAllRefs(any())).thenReturn(List.of(
      ObjectId.fromString("fcd0ef1831e4002ac43ea539f4094334c79ea9ec"),
      ObjectId.fromString("3f76a12f08a6ba0dc988c68b7f0b2cd190efc3c4"),
      ObjectId.fromString("86a6645eceefe8b9a247db5eb16e3d89a7e6e6d1")
    ));

    callUpdate(r -> r.setReloadLfs(true));

    org.mockito.ArgumentCaptor<Collection<ObjectId>> uninterestingRevisionsCaptor = forClass(Collection.class);

    verify(lfsLoader)
      .load(any(), any(), any(), any(), eq(repository), any(), any(), uninterestingRevisionsCaptor.capture());

    assertThat(uninterestingRevisionsCaptor.getValue())
      .isEmpty();
  }

  @Test
  public void shouldPassAllMirroredRefsToLfsLoaderOnUpdateWithLfsReloadWithoutChanges() throws IOException {
    callMirrorCommand();
    reset(lfsLoader);
    Collection<String> expectedMirroredRefs = gatherMirroredRefIds();

    callUpdate(r -> r.setReloadLfs(true));

    org.mockito.ArgumentCaptor<Collection<ObjectId>> interestingRevisionsCaptor = forClass(Collection.class);
    org.mockito.ArgumentCaptor<Collection<ObjectId>> uninterestingRevisionsCaptor = forClass(Collection.class);

    verify(lfsLoader)
      .load(any(), any(), any(), any(), eq(repository), any(), interestingRevisionsCaptor.capture(), uninterestingRevisionsCaptor.capture());

    assertThat(interestingRevisionsCaptor.getValue())
      .extracting(ObjectId::getName)
      .containsExactlyInAnyOrderElementsOf(expectedMirroredRefs);

    assertThat(uninterestingRevisionsCaptor.getValue())
      .isEmpty();
  }

  @Test
  public void shouldNotPassRejectedNewBranchToLfsLoaderOnUpdateWithLfsReload() throws IOException, GitAPIException {
    callMirrorCommand();
    reset(lfsLoader);
    Collection<String> expectedMirroredRefs = gatherMirroredRefIds();

    try (Git existingClone = Git.open(repositoryDirectory)) {
      existingClone.branchCreate()
        .setName("added-branch")
        .setStartPoint("9e93d8631675a89615fac56b09209686146ff3c0")
        .call();
    }

    callUpdate(r -> {
      r.setReloadLfs(true);
      r.setFilter(new MirrorFilter() {
        @Override
        public Filter getFilter(FilterContext context) {
          return new Filter() {
            @Override
            public Result acceptBranch(BranchUpdate branch) {
              if (branch.getBranchName().equals("added-branch")) {
                return Result.reject();
              }
              return Result.accept();
            }
          };
        }
      });
    });

    org.mockito.ArgumentCaptor<Collection<ObjectId>> interestingRevisionsCaptor = forClass(Collection.class);
    org.mockito.ArgumentCaptor<Collection<ObjectId>> uninterestingRevisionsCaptor = forClass(Collection.class);

    verify(lfsLoader)
      .load(any(), any(), any(), any(), eq(repository), any(), interestingRevisionsCaptor.capture(), uninterestingRevisionsCaptor.capture());

    assertThat(interestingRevisionsCaptor.getValue())
      .extracting(ObjectId::getName)
      .containsExactlyInAnyOrderElementsOf(expectedMirroredRefs)
      .doesNotContain("9e93d8631675a89615fac56b09209686146ff3c0");

    assertThat(uninterestingRevisionsCaptor.getValue())
      .isEmpty();
  }

  @Test
  public void shouldMarkMirrorAsFailedIfLfsFileFails() {
    doAnswer(invocation -> {
      invocation.getArgument(5, MirrorCommandResult.LfsUpdateResult.class).increaseFailureCount();
      return null;
    })
      .when(lfsLoader)
      .load(any(), any(), any(), any(), eq(repository), any(), any(), any());

    MirrorCommandResult mirrorCommandResult = callMirrorCommand();

    assertThat(mirrorCommandResult.getResult()).isEqualTo(FAILED);
  }

  @Test
  public void shouldNotCallLfsLoaderIfDeactivated() {
    callMirrorCommand(repositoryDirectory.getAbsolutePath(), c -> c.setIgnoreLfs(true));

    verify(lfsLoader, never())
      .load(any(), any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  public void shouldCallLfsLoaderIfIgnoreLfsIsSetButAlsoReloadLfs() {
    callMirrorCommand(repositoryDirectory.getAbsolutePath(), c -> {
      c.setIgnoreLfs(true);
      c.setReloadLfs(true);
    });

    verify(lfsLoader)
      .load(any(), any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  public void shouldKeepMasterIfMirroredInFirstSync() {
    GitMirrorCommand.DefaultBranchSelector selector =
      new GitMirrorCommand.DefaultBranchSelector("master", emptyList());

    selector.accepted(BRANCH, "master");
    selector.accepted(BRANCH, "something");

    assertThat(selector.newDefaultBranch("master")).get().isEqualTo("master");
  }

  @Test
  public void shouldKeepDefaultIfNotDeleted() {
    GitMirrorCommand.DefaultBranchSelector selector =
      new GitMirrorCommand.DefaultBranchSelector("master", BRANCHES);

    selector.accepted(BRANCH, "new");
    selector.deleted(BRANCH, "two");

    assertThat(selector.newDefaultBranch("master")).get().isEqualTo("master");
  }

  @Test
  public void shouldChangeDefaultIfInitialOneIsDeleted() {
    GitMirrorCommand.DefaultBranchSelector selector =
      new GitMirrorCommand.DefaultBranchSelector("master", BRANCHES);

    selector.deleted(BRANCH, "master");

    assertThat(selector.newDefaultBranch("master")).get().isEqualTo("one");
  }

  @Test
  public void shouldChangeDefaultIfInitialOneIsDeletedButNotFromDeleted() {
    GitMirrorCommand.DefaultBranchSelector selector =
      new GitMirrorCommand.DefaultBranchSelector("master", BRANCHES);

    selector.deleted(BRANCH, "master");
    selector.deleted(BRANCH, "one");
    selector.deleted(BRANCH, "three");

    assertThat(selector.newDefaultBranch("master")).get().isEqualTo("two");
  }

  @Test
  public void shouldChangeDefaultToRemainingBranchIfInitialOneIsDeleted() {
    GitMirrorCommand.DefaultBranchSelector selector =
      new GitMirrorCommand.DefaultBranchSelector("master", BRANCHES);

    selector.deleted(BRANCH, "master");
    selector.deleted(BRANCH, "one");
    selector.deleted(BRANCH, "three");

    assertThat(selector.newDefaultBranch("master")).get().isEqualTo("two");
  }

  @Test
  public void shouldChooseReplacementIfAllInitialBranchesAreDeleted() {
    GitMirrorCommand.DefaultBranchSelector selector =
      new GitMirrorCommand.DefaultBranchSelector("master", BRANCHES);

    selector.deleted(BRANCH, "master");
    selector.deleted(BRANCH, "one");
    selector.deleted(BRANCH, "two");
    selector.accepted(BRANCH, "new");
    selector.deleted(BRANCH, "three");

    assertThat(selector.newDefaultBranch("master")).get().isEqualTo("new");
  }

  @Test
  public void shouldPreferSourceHeadOverExistingDefault() {
    GitMirrorCommand.DefaultBranchSelector selector =
      new GitMirrorCommand.DefaultBranchSelector("master", BRANCHES);

    assertThat(selector.newDefaultBranch("two")).get().isEqualTo("two");
  }

  @Test
  public void shouldKeepExistingDefaultWhenSourceHeadCannotBeResolved() {
    GitMirrorCommand.DefaultBranchSelector selector =
      new GitMirrorCommand.DefaultBranchSelector("master", BRANCHES);

    assertThat(selector.newDefaultBranch(null)).get().isEqualTo("master");
  }

  @Test
  public void shouldChooseAlphabeticalBranchWhenNeitherDefaultIsAvailable() {
    GitMirrorCommand.DefaultBranchSelector selector =
      new GitMirrorCommand.DefaultBranchSelector("master", BRANCHES);
    BRANCHES.forEach(branch -> selector.deleted(BRANCH, branch));
    selector.accepted(BRANCH, "zebra");
    selector.accepted(BRANCH, "alpha");

    assertThat(selector.newDefaultBranch(null)).get().isEqualTo("alpha");
  }

  @Test
  public void shouldFailIfNoBranchRemainsAfterUpdate() {
    GitMirrorCommand.DefaultBranchSelector selector =
      new GitMirrorCommand.DefaultBranchSelector("master", BRANCHES);
    BRANCHES.forEach(branch -> selector.deleted(BRANCH, branch));

    assertThrows(IllegalStateException.class, () -> selector.newDefaultBranch(null));
  }

  @Test
  public void shouldChangeDefaultOnInitialSyncIfMasterIsRejected() {
    GitMirrorCommand.DefaultBranchSelector selector =
      new GitMirrorCommand.DefaultBranchSelector("master", emptyList());

    selector.accepted(BRANCH, "main");
    selector.deleted(BRANCH, "master");

    assertThat(selector.newDefaultBranch("master")).get().isEqualTo("main");
  }

  @Test
  public void shouldChangeDefaultOnInitialSyncIfMasterIsNotAvailable() {
    GitMirrorCommand.DefaultBranchSelector selector =
      new GitMirrorCommand.DefaultBranchSelector("master", emptyList());

    selector.accepted(BRANCH, "main");

    assertThat(selector.newDefaultBranch("master")).get().isEqualTo("main");
  }

  @Test
  public void shouldHandleCallbacks() {
    MirrorCommandBuilder.LogCallback logCallbackSpy = spy(MirrorCommandBuilder.LogCallback.class);
    GitMirrorCommand.ProgressMonitorAdapter progressMonitorAdapter = new GitMirrorCommand.ProgressMonitorAdapter(logCallbackSpy);

    progressMonitorAdapter.beginTask("Build bypass", 42);
    verify(logCallbackSpy).stepStarted("Build bypass", 42);

    progressMonitorAdapter.update(22);
    verify(logCallbackSpy).currentStepProgressed(22);

    progressMonitorAdapter.update(20);
    verify(logCallbackSpy).currentStepProgressed(42);

    progressMonitorAdapter.endTask();
    verify(logCallbackSpy).currentStepFinished();
  }

  private Updates callMirrorAndCollectUpdates() {
    Updates updates = new Updates();

    MirrorCommandRequest request = new MirrorCommandRequest();
    request.setSourceUrl(repositoryDirectory.getAbsolutePath());
    request.setFilter(new MirrorFilter() {
      @Override
      public Filter getFilter(FilterContext context) {
        return new Filter() {
          @Override
          public Result acceptTag(TagUpdate tagUpdate) {
            tagUpdate.getTag();
            updates.tagUpdates.add(tagUpdate);
            return Result.accept();
          }

          @Override
          public Result acceptBranch(BranchUpdate branchUpdate) {
            branchUpdate.getChangeset();
            updates.branchUpdates.add(branchUpdate);
            return Result.accept();
          }
        };
      }
    });

    command.mirror(request);
    return updates;
  }

  private class Updates {
    private final List<MirrorFilter.BranchUpdate> branchUpdates = new ArrayList<>();
    private final List<MirrorFilter.TagUpdate> tagUpdates = new ArrayList<>();
  }

  private static class RecordingLogCallback implements MirrorCommandBuilder.LogCallback {
    private final List<String> events = new ArrayList<>();

    @Override
    public void stepStarted(String step, int totalWork) {
      events.add("started:" + step + ":" + totalWork);
    }

    @Override
    public void currentStepProgressed(int completedWork) {
      events.add("progressed:" + completedWork);
    }

    @Override
    public void currentStepFinished() {
      events.add("finished");
    }
  }

  private RevObject getRevObject(Git existingClone, String revision) throws IOException {
    RevWalk walk = new RevWalk(existingClone.getRepository());
    ObjectId id = existingClone.getRepository().resolve(revision);
    return walk.parseAny(id);
  }

  private MirrorCommandResult callUpdate(Consumer<MirrorCommandRequest> requestModifier) {
    MirrorCommandRequest request = new MirrorCommandRequest();
    request.setSourceUrl(repositoryDirectory.getAbsolutePath());
    requestModifier.accept(request);
    return command.update(request);
  }

  private Git createIndependentSource(String branch) throws IOException, GitAPIException {
    Git source = Git.init().setDirectory(tempFolder.newFolder()).setInitialBranch(branch).call();
    source.commit().setAllowEmpty(true).setMessage("Independent source history")
      .setAuthor("Mirror Test", "mirror@example.com").setCommitter("Mirror Test", "mirror@example.com").call();
    return source;
  }

  private Collection<String> gatherMirroredRefIds() throws IOException {
    try (Repository mirroredRepository = GitUtil.open(clone)) {
      Collection<String> mirroredRefs = new ArrayList<>();
      gatherMirroredRefIds(mirroredRepository, Constants.R_HEADS, mirroredRefs);
      gatherMirroredRefIds(mirroredRepository, Constants.R_TAGS, mirroredRefs);
      return mirroredRefs;
    }
  }

  private void gatherMirroredRefIds(Repository mirroredRepository, String prefix, Collection<String> mirroredRefs) throws IOException {
    for (Ref ref : mirroredRepository.getRefDatabase().getRefsByPrefix(prefix)) {
      if (ref.getObjectId() != null) {
        mirroredRefs.add(ref.getObjectId().getName());
      }
    }
  }

  private Optional<Ref> findBranch(Git git, String branchName) throws GitAPIException {
    return git.branchList().call().stream().filter(ref -> ref.getName().equals("refs/heads/" + branchName)).findFirst();
  }

  private Optional<Ref> findTag(Git git, String tagName) throws GitAPIException {
    return git.tagList().call().stream().filter(ref -> ref.getName().equals("refs/tags/" + tagName)).findFirst();
  }

  private MirrorCommandResult callMirrorCommand() {
    return callMirrorCommand(repositoryDirectory.getAbsolutePath(), c -> {
    });
  }

  private MirrorCommandResult callMirrorCommand(String source, Consumer<MirrorCommandRequest> requestConsumer) {
    MirrorCommandRequest request = new MirrorCommandRequest();
    request.setSourceUrl(source);
    requestConsumer.accept(request);
    return command.mirror(request);
  }

  private Consumer<MirrorCommandRequest> createCredential(String wrong, String credentials) {
    return request -> request.setCredentials(singletonList(new SimpleUsernamePasswordCredential(wrong, credentials.toCharArray())));
  }

  private GitContext createMirrorContext(File clone) {
    return new GitContext(clone, repository, new GitRepositoryConfigStoreProvider(InMemoryConfigurationStoreFactory.create()), new GitConfig());
  }

  private static class DenyAllMirrorFilter implements MirrorFilter {
    @Override
    public Filter getFilter(FilterContext context) {
      return new Filter() {
        @Override
        public Result acceptBranch(BranchUpdate branch) {
          return Result.reject();
        }

        @Override
        public Result acceptTag(TagUpdate tag) {
          return Result.reject();
        }
      };
    }
  }

  private static class DenyAllWithReasonMirrorFilter implements MirrorFilter {

    private final String reason;

    private DenyAllWithReasonMirrorFilter(String reason) {
      this.reason = reason;
    }

    @Override
    public Filter getFilter(FilterContext context) {
      return new Filter() {
        @Override
        public Result acceptBranch(BranchUpdate branch) {
          return Result.reject(reason);
        }

        @Override
        public Result acceptTag(TagUpdate tag) {
          return Result.reject(reason);
        }
      };
    }
  }

  private static class ErroneousMirrorFilterThrowingExceptions implements MirrorFilter {

    @Override
    public Filter getFilter(FilterContext context) {
      return new Filter() {
        @Override
        public Result acceptBranch(BranchUpdate branch) {
          throw new RuntimeException("this branch creates an exception");
        }

        @Override
        public Result acceptTag(TagUpdate tag) {
          throw new RuntimeException("this tag creates an exception");
        }
      };
    }
  }

  private interface InvocationCheck {
    void invoked();
  }

  private class KeepingWorkingCopyPool extends NoneCachingWorkingCopyPool {

    public KeepingWorkingCopyPool(WorkdirProvider workdirProvider) {
      super(workdirProvider);
    }

    @Override
    public <R, W> WorkingCopy<R, W> getWorkingCopy(SimpleWorkingCopyFactory<R, W, ?>.WorkingCopyContext context) {
      WorkingCopy<R, W> workingCopy = super.getWorkingCopy(context);
      if (workingCopy.getWorkingRepository() instanceof Repository gitRepository) {
        workingCopyRepository = gitRepository;
        if (initialWorkingCopyBranch != null) {
          try {
            gitRepository.updateRef(Constants.HEAD, true).link(Constants.R_HEADS + initialWorkingCopyBranch);
          } catch (IOException e) {
            throw new AssertionError(e);
          }
        }
      }
      return workingCopy;
    }

    @Override
    public void contextClosed(SimpleWorkingCopyFactory<?, ?, ?>.WorkingCopyContext workingCopyContext, File workdir) {
      workdirAfterClose = workdir;
    }
  }

  @Override
  protected String getZippedRepositoryResource()
  {
    return "sonia/scm/repository/spi/scm-git-spi-mirror-test.zip";
  }
}
