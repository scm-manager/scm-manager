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

import org.eclipse.jgit.transport.RemoteRefUpdate;
import io.micrometer.core.instrument.MeterRegistry;
import com.google.common.base.Stopwatch;
import com.google.inject.assistedinject.Assisted;
import jakarta.inject.Inject;
import org.apache.commons.lang.StringUtils;
import org.eclipse.jgit.api.FetchCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.LsRemoteCommand;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.EmptyProgressMonitor;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefDatabase;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevObject;
import org.eclipse.jgit.revwalk.RevTag;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.FetchResult;
import org.eclipse.jgit.transport.ReceiveCommand;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import sonia.scm.api.v2.resources.GitRepositoryConfigStoreProvider;
import sonia.scm.repository.Changeset;
import sonia.scm.repository.GitChangesetConverter;
import sonia.scm.repository.GitChangesetConverterFactory;
import sonia.scm.repository.GitHeadModifier;
import sonia.scm.repository.GitWorkingCopyFactory;
import sonia.scm.repository.InternalRepositoryException;
import sonia.scm.repository.Tag;
import sonia.scm.repository.api.MirrorCommandBuilder;
import sonia.scm.repository.api.MirrorCommandResult;
import sonia.scm.repository.api.MirrorCommandResult.ResultType;
import sonia.scm.repository.api.MirrorFailureReason;
import sonia.scm.repository.api.MirrorFilter;
import sonia.scm.repository.api.MirrorFilter.Result;
import sonia.scm.repository.spi.LfsLoader.LfsLoaderLogger;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import static java.lang.String.format;
import static java.util.Collections.emptyList;
import static java.util.Collections.unmodifiableMap;
import static java.util.Optional.empty;
import static java.util.Optional.of;
import static org.eclipse.jgit.lib.RefUpdate.Result.NEW;
import static sonia.scm.repository.api.MirrorCommandResult.ResultType.FAILED;
import static sonia.scm.repository.api.MirrorCommandResult.ResultType.OK;
import static sonia.scm.repository.api.MirrorCommandResult.ResultType.REJECTED_UPDATES;
import static sonia.scm.repository.spi.MirrorCommand.metricsRepositoryTags;

/**
 * Implementation of the mirror command for git.
 *
 * The general workflow is the same for the first call and all subsequent updates and looks like this:
 *
 * <ol>
 *   <li>Create a local working copy for the repository.</li>
 *   <li>Fetch updates from the source and override all local refs in the working copy
 *     (like <code>git fetch "refs/heads/*:refs/heads/*" "refs/tags/*:refs/tags/*"</code>).</li>
 *   <li>Evaluate every branch and tag, including unchanged refs, and apply the filter outcome. If an update is rejected,
 *     the reference is set to its old oid (or deleted, if this is a new reference).</li>
 *   <li>Push the changed references from the working copy to the repository.</li>
 *   <li>Release the working copy.</li>
 * </ol>
 */
public class GitMirrorCommand extends AbstractGitCommand implements MirrorCommand {

  private static final Logger LOG = LoggerFactory.getLogger(GitMirrorCommand.class);

  private final MirrorHttpConnectionProvider mirrorHttpConnectionProvider;
  private final GitChangesetConverterFactory converterFactory;
  private final GitTagConverter gitTagConverter;
  private final GitWorkingCopyFactory workingCopyFactory;
  private final GitHeadModifier gitHeadModifier;
  private final GitRepositoryConfigStoreProvider storeProvider;
  private final MeterRegistry registry;
  private final LfsLoader lfsLoader;

  @Inject
  GitMirrorCommand(@Assisted GitContext context,
                   MirrorHttpConnectionProvider mirrorHttpConnectionProvider,
                   GitChangesetConverterFactory converterFactory,
                   GitTagConverter gitTagConverter,
                   GitWorkingCopyFactory workingCopyFactory,
                   GitHeadModifier gitHeadModifier,
                   GitRepositoryConfigStoreProvider storeProvider,
                   LfsLoader lfsLoader,
                   MeterRegistry registry) {
    super(context);
    this.registry = registry;
    this.mirrorHttpConnectionProvider = mirrorHttpConnectionProvider;
    this.converterFactory = converterFactory;
    this.gitTagConverter = gitTagConverter;
    this.workingCopyFactory = workingCopyFactory;
    this.gitHeadModifier = gitHeadModifier;
    this.storeProvider = storeProvider;
    this.lfsLoader = lfsLoader;
  }

  @Override
  public MirrorCommandResult mirror(MirrorCommandRequest mirrorCommandRequest) {
    return update(mirrorCommandRequest);
  }

  @Override
  public MirrorCommandResult update(MirrorCommandRequest mirrorCommandRequest) {
    // we have to select an existing branch here (and we cannot depend on a correct "default branch" in the
    // configuration), because otherwise the clone will fail with an unresolvable branch.
    String headBranch = resolveHeadBranch();
    return inClone(git -> new Worker(context, mirrorCommandRequest, this.repository, git), workingCopyFactory, headBranch);
  }

  private String resolveHeadBranch() {
    try {
      Repository repository = context.open();
      Ref headRef = repository.findRef(Constants.HEAD);
      if (headRef == null) {
        throw new InternalRepositoryException(context.getRepository(), "Cannot handle missing HEAD in repository");
      }
      return headRef.getTarget().getName().substring("refs/heads/".length());
    } catch (IOException e) {
      throw new InternalRepositoryException(context.getRepository(), "could not resolve HEAD", e);
    }
  }

  private class Worker extends GitCloneWorker<MirrorCommandResult> {

    private final MirrorCommandRequest mirrorCommandRequest;
    private final MirrorLogWithCallback mirrorLog;
    private final Stopwatch stopwatch;

    private final DefaultBranchSelector defaultBranchSelector;
    private final GitMirrorRefDeleter refDeleter;
    private final GitMirrorTransportConfigurer transportConfigurer;

    private final Git git;

    private final Collection<String> deletedRefs = new ArrayList<>();
    private final MirrorCommandResult.LfsUpdateResult lfsUpdateResult = new MirrorCommandResult.LfsUpdateResult();

    private FetchResult fetchResult;
    private GitFilterContext filterContext;
    private Collection<GitMirrorRefUpdate> references;
    private MirrorFilter.Filter filter;

    private ResultType result = OK;

    private Worker(GitContext context, MirrorCommandRequest mirrorCommandRequest, sonia.scm.repository.Repository repository, Git git) {
      super(git, context, repository);
      this.mirrorCommandRequest = mirrorCommandRequest;
      this.mirrorLog = new MirrorLogWithCallback(mirrorCommandRequest.getProgressCallback());
      this.git = git;
      stopwatch = Stopwatch.createStarted();
      defaultBranchSelector = new DefaultBranchSelector(git);
      refDeleter = new GitMirrorRefDeleter(git.getRepository());
      transportConfigurer = new GitMirrorTransportConfigurer(mirrorHttpConnectionProvider, mirrorCommandRequest, mirrorLog);
    }

    @Override
    void observePush(Collection<RemoteRefUpdate> updates) {
      for (var update : updates) {
        if (update.getStatus() == RemoteRefUpdate.Status.OK) {
          String metric = update.isDelete() ? "deleted" : "updated";
          registry.counter(METRICS_PREFIX + "refs." + metric, metricsRepositoryTags(repository)).increment();
        }
      }
    }

    MirrorCommandResult run() {
      try {
        return doUpdate();
      } catch (GitAPIException | IOException e) {
        result = FAILED;
        LOG.info("got exception while trying to synchronize mirror for repository {}", context.getRepository(), e);
        mirrorLog.add("failed to synchronize: " + e.getMessage());
        MirrorFailureReason reason = transportConfigurer.failureReason(e);
        if (reason == MirrorFailureReason.PROXY) {
          mirrorLog.add("The proxy refused the HTTP(S) tunnel to the mirror source. Check the proxy settings and access rules.");
        }
        return new MirrorCommandResult(FAILED, mirrorLog.getLog(), stopwatch.stop().elapsed(), lfsUpdateResult, reason);
      }
    }

    private MirrorCommandResult doUpdate() throws GitAPIException, IOException {
      copyRemoteRefsToMain();
      Collection<ObjectId> existingRevisions = mirrorCommandRequest.isReloadLfs() ? emptyList() : gatherAllRefs();
      fetchResult = createFetchCommand().call();
      references = gatherReferences();
      filterContext = new GitFilterContext();
      filter = mirrorCommandRequest.getFilter().getFilter(filterContext);

      if (fetchResult.getTrackingRefUpdates().isEmpty()) {
        LOG.trace("No updates found for mirror repository {}", repository);
        mirrorLog.add("No updates found");
      }
      Collection<ObjectId> accepted = new HashSet<>();
      handleBranches(accepted);
      handleTags(accepted);
      if (result == FAILED) {
        return new MirrorCommandResult(result, mirrorLog.getLog(), stopwatch.stop().elapsed(), lfsUpdateResult);
      }
      String newDefaultBranch = defaultBranchSelector.newDefaultBranch(getSourceDefaultBranch()).orElseThrow();
      boolean defaultBranchChanged = !StringUtils.equals(getCurrentDefaultBranch(), newDefaultBranch);
      setWorkingCopyHead(newDefaultBranch);
      refDeleter.deleteDeferred();

      if (mirrorCommandRequest.isReloadLfs()) {
        gatherAllMirroredRefs(accepted);
      }
      if (!fetchResult.getTrackingRefUpdates().isEmpty() || mirrorCommandRequest.isReloadLfs()) {
        if (mirrorCommandRequest.isReloadLfs() || !mirrorCommandRequest.isIgnoreLfs()) {
          mirrorLog.add("Checking for LFS files");
          loadLfsFiles(accepted, existingRevisions);
        } else {
          mirrorLog.add("Skipping LFS files");
        }
      }

      if (!defaultBranchSelector.isChanged() && !defaultBranchChanged) {
        if (!fetchResult.getTrackingRefUpdates().isEmpty()) {
          mirrorLog.add("No effective changes detected");
        }
        return new MirrorCommandResult(result, mirrorLog.getLog(), stopwatch.stop().elapsed(), lfsUpdateResult);
      }

      gitHeadModifier.ensure(repository, newDefaultBranch);
      storeProvider.setDefaultBranch(repository, newDefaultBranch);

      if (defaultBranchSelector.isChanged()) {
        String[] pushRefSpecs = generatePushRefSpecs().toArray(new String[0]);
        forcePush(pushRefSpecs);
      }
      ResultType finalResult = lfsUpdateResult.hasFailures()? FAILED: result;
      return new MirrorCommandResult(finalResult, mirrorLog.getLog(), stopwatch.stop().elapsed(), lfsUpdateResult);
    }

    private void loadLfsFiles(Collection<ObjectId> accepted, Collection<ObjectId> existingRevisions) {
      mirrorLog.callback.stepStarted("Loading LFS files", 0);
      try {
        LfsLoaderLogger lfsLoaderLogger = new MirrorLfsLoaderLogger();

        lfsLoader.load(
          git.getRepository(),
          lfsLoaderLogger,
          mirrorHttpConnectionProvider.createHttpConnectionFactory(mirrorCommandRequest, mirrorLog),
          mirrorCommandRequest.getSourceUrl(),
          repository,
          lfsUpdateResult,
          accepted,
          existingRevisions
        );
      } finally {
        mirrorLog.callback.currentStepFinished();
      }
    }

    private class MirrorLfsLoaderLogger implements LfsLoaderLogger {
      @Override
      public void failed(Exception e) {
        mirrorLog.add("Failed to load lfs file:");
        mirrorLog.add(e.getMessage());
      }

      @Override
      public void loading(String name) {
        mirrorLog.add(String.format("Loading lfs file with id '%s'", name));
      }
    }

    private String getSourceDefaultBranch() throws GitAPIException {
      Ref head = fetchResult.getAdvertisedRef(Constants.HEAD);
      if (head == null) {
        // Protocol v2 fetches may advertise only the requested branches and tags once local HEAD resolves.
        LsRemoteCommand lookup = git.lsRemote().setRemote(mirrorCommandRequest.getSourceUrl());
        transportConfigurer.configure(lookup);
        head = lookup.call().stream().filter(ref -> Constants.HEAD.equals(ref.getName())).findFirst().orElse(null);
      }
      if (head != null && head.isSymbolic()) {
        String name = head.getLeaf().getName();
        if (name.startsWith(Constants.R_HEADS)) {
          return name.substring(Constants.R_HEADS.length());
        }
      }
      return null;
    }

    private void setWorkingCopyHead(String newDefaultBranch) {
      try {
        String oldBranch = getCurrentDefaultBranch();
        if (!StringUtils.equals(oldBranch, newDefaultBranch)) {
          mirrorLog.add("Setting default branch to '" + newDefaultBranch + "'.");
          RefUpdate refUpdate = git.getRepository().getRefDatabase().newUpdate(Constants.HEAD, true);
          refUpdate.setForceUpdate(true);
          RefUpdate.Result result = refUpdate.link(Constants.R_HEADS + newDefaultBranch);
          if (result != RefUpdate.Result.FORCED) {
            throw new InternalRepositoryException(getRepository(), "Could not set HEAD to new default branch");
          }
        }
      } catch (IOException e) {
        throw new InternalRepositoryException(getRepository(), "Error while switching branch to change default branch", e);
      }
    }

    private String getCurrentDefaultBranch() {
      try {
        return git.getRepository().getBranch();
      } catch (IOException e) {
        return null;
      }
    }

    private Collection<String> generatePushRefSpecs() {
      Collection<String> refSpecs = new ArrayList<>();
      refSpecs.add("refs/heads/*:refs/heads/*");
      refSpecs.add("refs/tags/*:refs/tags/*");
      deletedRefs.forEach(deletedRef -> refSpecs.add(":" + deletedRef));
      return refSpecs;
    }

    private void copyRemoteRefsToMain() {
      LOG.trace("Copy remote refs to main");
      try {
        RefDatabase refDatabase = git.getRepository().getRefDatabase();
        refDatabase.getRefs()
          .stream()
          .filter(ref -> ref.getName().startsWith("refs/remotes/origin/"))
          .forEach(
          ref -> {
            try {
              LOG.trace("Copying reference {}", ref);
              String baseName = ref.getName().substring("refs/remotes/origin/".length());
              RefUpdate refUpdate = refDatabase.newUpdate("refs/heads/" + baseName, true);
              refUpdate.setNewObjectId(ref.getObjectId());
              refUpdate.forceUpdate();
            } catch (IOException e) {
              throw new InternalRepositoryException(context.getRepository(), "Failed to copy origin remote refs " + ref.getName(), e);
            }
          }
        );
      } catch (IOException e) {
        throw new InternalRepositoryException(context.getRepository(), "Failed to copy remote refs", e);
      }
    }

    private Collection<ObjectId> gatherAllRefs() {
      try {
        return lfsLoader.gatherAllRefs(git.getRepository());
      } catch (IOException e) {
        throw new InternalRepositoryException(context.getRepository(), "Failed to gather existing refs", e);
      }
    }

    private void gatherAllMirroredRefs(Collection<ObjectId> accepted) {
      try {
        gatherRefsByPrefix(Constants.R_HEADS, accepted);
        gatherRefsByPrefix(Constants.R_TAGS, accepted);
      } catch (IOException e) {
        throw new InternalRepositoryException(context.getRepository(), "Failed to gather all mirrored refs", e);
      }
    }

    private void gatherRefsByPrefix(String prefix, Collection<ObjectId> accepted) throws IOException {
      for (Ref ref : git.getRepository().getRefDatabase().getRefsByPrefix(prefix)) {
        if (ref.getObjectId() != null) {
          accepted.add(ref.getObjectId());
        }
      }
    }

    private Collection<GitMirrorRefUpdate> gatherReferences() {
      Map<String, GitMirrorRefUpdate> refs = new LinkedHashMap<>();
      fetchResult.getTrackingRefUpdates().forEach(update ->
        refs.put(update.getLocalName(), new GitMirrorRefUpdate(update)));
      try {
        for (String prefix : List.of(Constants.R_HEADS, Constants.R_TAGS)) {
          for (Ref ref : git.getRepository().getRefDatabase().getRefsByPrefix(prefix)) {
            refs.putIfAbsent(ref.getName(), new GitMirrorRefUpdate(ref));
          }
        }
      } catch (IOException e) {
        throw new InternalRepositoryException(repository, "Could not gather mirror references", e);
      }
      return refs.values();
    }

    private void handleBranches(Collection<ObjectId> accepted) {
      LoggerWithHeader logger = new LoggerWithHeader("Branches:");
      doForEachRefStartingWith("refs/heads", ref -> handleBranch(logger, ref, accepted));
    }

    private void handleBranch(LoggerWithHeader logger, GitMirrorRefUpdate ref, Collection<ObjectId> accepted) {
      MirrorReferenceUpdateHandler refHandler = new MirrorReferenceUpdateHandler(logger, ref, RefType.BRANCH);
      refHandler.handleRef(ref1 -> refHandler.testFilterForBranch())
        .ifPresent(accepted::add);
    }

    private void handleTags(Collection<ObjectId> accepted) {
      LoggerWithHeader logger = new LoggerWithHeader("Tags:");
      doForEachRefStartingWith("refs/tags", ref -> handleTag(logger, ref, accepted));
    }

    private void handleTag(LoggerWithHeader logger, GitMirrorRefUpdate ref, Collection<ObjectId> accepted) {
      MirrorReferenceUpdateHandler refHandler = new MirrorReferenceUpdateHandler(logger, ref, RefType.TAG);
      refHandler.handleRef(ref1 -> refHandler.testFilterForTag())
        .ifPresent(accepted::add);
    }

    private class MirrorReferenceUpdateHandler {
      private final LoggerWithHeader logger;
      private final GitMirrorRefUpdate ref;
      private final RefType refType;

      public MirrorReferenceUpdateHandler(LoggerWithHeader logger, GitMirrorRefUpdate ref, RefType refType) {
        this.logger = logger;
        this.ref = ref;
        this.refType = refType;
      }

      private Optional<ObjectId> handleRef(Function<GitMirrorRefUpdate, Result<?>> filter) {
        LOG.trace("Handling {}", ref.getLocalName());
        Result<?> filterResult = filter.apply(ref);
        if (!ref.isUnchanged() && !filterResult.isAccepted()) {
          String category = filterResult.getRejectionReason().map(Enum::name).map(s -> s.toLowerCase(Locale.ROOT)).orElse("unknown");
          registry.counter(METRICS_PREFIX + "refs.rejected", metricsRepositoryTags(repository).and("reason", category)).increment();
        }
        try {
          String referenceName = ref.getLocalName().substring("refs/".length() + refType.refPath.length());
          if (filterResult.isRemovalRequested()) {
            refDeleter.delete(ref.getLocalName());
            boolean existedInDestination = !ObjectId.zeroId().equals(ref.getOldObjectId());
            if (existedInDestination) {
              deletedRefs.add(ref.getLocalName());
              defaultBranchSelector.deleted(refType, referenceName);
            }
            logger.logChange(ref, referenceName, existedInDestination ? "deleted" : "skipped", filterResult.getRemoveReason());
          } else if (ref.isUnchanged()) {
            return empty();
          } else if (filterResult.isAccepted()) {
            LOG.trace("Accepted ref {}", ref.getLocalName());
            return handleAcceptedReference(referenceName);
          } else {
            LOG.trace("Rejected ref {}", ref.getLocalName());
            handleRejectedRef(referenceName, filterResult);
          }
        } catch (Exception e) {
          handleReferenceUpdateException(e);
        }
        return empty();
      }

      private Result<?> testFilterForBranch() {
        try {
          return filter.acceptBranch(filterContext.getBranchUpdate(ref.getLocalName()));
        } catch (Exception e) {
          return handleExceptionFromFilter(e);
        }
      }

      private void handleReferenceUpdateException(Exception e) {
        result = FAILED;
        LOG.warn("got exception processing ref {} in repository {}", ref.getLocalName(), GitMirrorCommand.this.repository, e);
        mirrorLog.add(format("got error processing reference %s: %s", ref.getLocalName(), e.getMessage()));
        mirrorLog.add("mirror may be damaged");
      }

      private void handleRejectedRef(String referenceName, Result<?> filterResult) throws IOException {
        if (result != FAILED) {
          result = REJECTED_UPDATES;
        }
        LOG.trace("{} ref rejected in {}: {}", refType.typeForLog, GitMirrorCommand.this.repository, ref.getLocalName());
        if (ref.getResult() == NEW) {
          refDeleter.delete(ref.getLocalName());
        } else {
          updateReference(ref.getLocalName(), ref.getOldObjectId());
        }
        logger.logChange(ref, referenceName, "update rejected", filterResult.getRejectReason());
      }

      private Optional<ObjectId> handleAcceptedReference(String referenceName) throws IOException {
        String targetRef = "refs/" + refType.refPath + referenceName;
        if (isDeletedReference(ref)) {
          LOG.trace("deleting {} ref in {}: {}", refType.typeForLog, GitMirrorCommand.this.repository, targetRef);
          defaultBranchSelector.deleted(refType, referenceName);
          logger.logChange(ref, referenceName, "deleted");
          refDeleter.delete(targetRef);
          deletedRefs.add(targetRef);
          return empty();
        } else {
          LOG.trace("updating {} ref in {}: {}", refType.typeForLog, GitMirrorCommand.this.repository, targetRef);
          defaultBranchSelector.accepted(refType, referenceName);
          logger.logChange(ref, referenceName, getUpdateType(ref));
          return Optional.of(ref.getNewObjectId());
        }
      }

      private Result<?> testFilterForTag() {
        try {
          return filter.acceptTag(filterContext.getTagUpdate(ref.getLocalName()));
        } catch (Exception e) {
          return handleExceptionFromFilter(e);
        }
      }

      private Result<?> handleExceptionFromFilter(Exception e) {
        LOG.warn("got exception from filter for ref {} in repository {}", ref.getLocalName(), GitMirrorCommand.this.repository, e);
        mirrorLog.add("! got error checking filter for update: " + e.getMessage());
        return Result.reject("exception in filter");
      }

      private boolean isDeletedReference(GitMirrorRefUpdate ref) {
        return ref.asReceiveCommand().getType() == ReceiveCommand.Type.DELETE;
      }

      private void updateReference(String reference, ObjectId objectId) throws IOException {
        LOG.trace("updating ref in {}: {} -> {}", GitMirrorCommand.this.repository, reference, objectId);
        RefUpdate refUpdate = git.getRepository().getRefDatabase().newUpdate(reference, true);
        refUpdate.setNewObjectId(objectId);
        refUpdate.forceUpdate();
      }

      private String getUpdateType(GitMirrorRefUpdate trackingRefUpdate) {
        return trackingRefUpdate.getResult().name().toLowerCase(Locale.ENGLISH);
      }
    }

    private class LoggerWithHeader {
      private final String header;
      private boolean headerWritten = false;

      private LoggerWithHeader(String header) {
        this.header = header;
      }

      void logChange(GitMirrorRefUpdate ref, String branchName, String action, Optional<String> reason) {
        logChange(ref, branchName, reason.map(cause -> action + ": " + cause).orElse(action));
      }

      void logChange(GitMirrorRefUpdate ref, String branchName, String type) {
        logLine(
          format("- %s..%s %s (%s)",
            ref.getOldObjectId().abbreviate(9).name(),
            ref.getNewObjectId().abbreviate(9).name(),
            branchName,
            type
          ));
      }

      void logLine(String line) {
        if (!headerWritten) {
          headerWritten = true;
          mirrorLog.add(header);
        }
        mirrorLog.add(line);
      }
    }

    private void doForEachRefStartingWith(String prefix, RefUpdateConsumer refUpdateConsumer) {
      references
        .stream()
        .filter(ref -> ref.getLocalName().startsWith(prefix))
        .forEach(ref -> {
          try {
            refUpdateConsumer.accept(ref);
          } catch (IOException e) {
            throw new InternalRepositoryException(GitMirrorCommand.this.repository, "error updating mirror references", e);
          }
        });
    }

    private FetchCommand createFetchCommand() {
      FetchCommand fetchCommand = Git.wrap(git.getRepository()).fetch()
        .setRefSpecs("refs/heads/*:refs/heads/*", "refs/tags/*:refs/tags/*")
        .setForceUpdate(true)
        .setRemoveDeletedRefs(true)
        .setRemote(mirrorCommandRequest.getSourceUrl())
        .setProgressMonitor(new ProgressMonitorAdapter(mirrorLog.callback));
      transportConfigurer.configure(fetchCommand);

      return fetchCommand;
    }

    private class GitFilterContext implements MirrorFilter.FilterContext {

      private final Map<String, MirrorFilter.BranchUpdate> branchUpdates;
      private final Map<String, MirrorFilter.TagUpdate> tagUpdates;

      public GitFilterContext() {
        Map<String, MirrorFilter.BranchUpdate> extractedBranchUpdates = new HashMap<>();
        Map<String, MirrorFilter.TagUpdate> extractedTagUpdates = new HashMap<>();

        references.forEach(refUpdate -> {
          if (refUpdate.getLocalName().startsWith("refs/heads")) {
            extractedBranchUpdates.put(refUpdate.getLocalName(), new GitBranchUpdate(refUpdate));
          }
          if (refUpdate.getLocalName().startsWith("refs/tags")) {
            extractedTagUpdates.put(refUpdate.getLocalName(), new GitTagUpdate(refUpdate));
          }
        });

        this.branchUpdates = unmodifiableMap(extractedBranchUpdates);
        this.tagUpdates = unmodifiableMap(extractedTagUpdates);
      }

      @Override
      public Collection<MirrorFilter.BranchUpdate> getBranchUpdates() {
        return branchUpdates.values();
      }

      @Override
      public Collection<MirrorFilter.TagUpdate> getTagUpdates() {
        return tagUpdates.values();
      }

      MirrorFilter.BranchUpdate getBranchUpdate(String ref) {
        return branchUpdates.get(ref);
      }

      MirrorFilter.TagUpdate getTagUpdate(String ref) {
        return tagUpdates.get(ref);
      }
    }

    private class GitBranchUpdate implements MirrorFilter.BranchUpdate {

      private final GitMirrorRefUpdate refUpdate;

      private final String branchName;

      private Changeset changeset;

      public GitBranchUpdate(GitMirrorRefUpdate refUpdate) {
        this.refUpdate = refUpdate;
        this.branchName = refUpdate.getLocalName().substring("refs/heads/".length());
      }

      @Override
      public String getBranchName() {
        return branchName;
      }

      @Override
      public Optional<Changeset> getChangeset() {
        if (getUpdateType().filter(type -> type == MirrorFilter.UpdateType.DELETE).isPresent()) {
          return empty();
        }
        if (changeset == null) {
          changeset = computeChangeset();
        }
        return of(changeset);
      }

      @Override
      public Optional<String> getNewRevision() {
        if (getUpdateType().filter(type -> type == MirrorFilter.UpdateType.DELETE).isPresent()) {
          return empty();
        }
        return of(refUpdate.getNewObjectId().name());
      }

      @Override
      public Optional<String> getOldRevision() {
        if (getUpdateType().filter(type -> type == MirrorFilter.UpdateType.CREATE).isPresent()) {
          return empty();
        }
        return of(refUpdate.getOldObjectId().name());
      }

      @Override
      public Optional<MirrorFilter.UpdateType> getUpdateType() {
        return refUpdate.isUnchanged() ? empty() : getUpdateTypeFor(refUpdate.asReceiveCommand());
      }

      @Override
      public boolean isForcedUpdate() {
        return refUpdate.getResult() == RefUpdate.Result.FORCED;
      }

      private Changeset computeChangeset() {
        try (RevWalk revWalk = new RevWalk(git.getRepository()); GitChangesetConverter gitChangesetConverter = converter(revWalk)) {
          RevCommit revCommit = revWalk.parseCommit(refUpdate.getNewObjectId());
          return gitChangesetConverter.createChangeset(revCommit, refUpdate.getLocalName());
        } catch (Exception e) {
          throw new InternalRepositoryException(context.getRepository(), "got exception while validating branch", e);
        }
    }

    private GitChangesetConverter converter(RevWalk revWalk) {
      return converterFactory.builder(git.getRepository())
        .withRevWalk(revWalk)
        .withAdditionalPublicKeys(mirrorCommandRequest.getPublicKeys())
        .create();
      }
    }

    private class GitTagUpdate implements MirrorFilter.TagUpdate {

      private final GitMirrorRefUpdate refUpdate;

      private final String tagName;

      private Tag tag;

      public GitTagUpdate(GitMirrorRefUpdate refUpdate) {
        this.refUpdate = refUpdate;
        this.tagName = refUpdate.getLocalName().substring("refs/tags/".length());
      }

      @Override
      public String getTagName() {
        return tagName;
      }

      @Override
      public Optional<Tag> getTag() {
        if (getUpdateType().filter(type -> type == MirrorFilter.UpdateType.DELETE).isPresent()) {
          return empty();
        }
        if (tag == null) {
          tag = computeTag();
        }
        return of(tag);
      }

      @Override
      public Optional<String> getNewRevision() {
        return refUpdate.isUnchanged() ? of(refUpdate.getNewObjectId().name()) : getTag().map(Tag::getRevision);
      }

      @Override
      public Optional<String> getOldRevision() {
        if (getUpdateType().filter(type -> type == MirrorFilter.UpdateType.CREATE).isPresent()) {
          return empty();
        }
        return of(refUpdate.getOldObjectId().name());
      }

      @Override
      public Optional<MirrorFilter.UpdateType> getUpdateType() {
        return refUpdate.isUnchanged() ? empty() : getUpdateTypeFor(refUpdate.asReceiveCommand());
      }

      private Tag computeTag() {
        try (RevWalk revWalk = new RevWalk(git.getRepository())) {
          RevObject revObject = revWalk.parseAny(refUpdate.getNewObjectId());
          if (revObject.getType() == Constants.OBJ_TAG) {
            RevTag revTag = revWalk.parseTag(revObject.getId());
            return gitTagConverter.buildTag(revTag, revWalk);
          } else if (revObject.getType() == Constants.OBJ_COMMIT) {
            Ref ref = git.getRepository().getRefDatabase().findRef(refUpdate.getLocalName());
            Tag t = gitTagConverter.buildTag(git.getRepository(), revWalk, ref);
            return new Tag(tagName, t.getRevision(), t.getDate().orElse(null), t.getDeletable());
          } else {
            throw new InternalRepositoryException(context.getRepository(), "invalid object type for tag");
          }
        } catch (Exception e) {
          throw new InternalRepositoryException(context.getRepository(), "got exception while validating tag", e);
        }
      }
    }

    private Optional<MirrorFilter.UpdateType> getUpdateTypeFor(ReceiveCommand receiveCommand) {
      return switch (receiveCommand.getType()) {
        case UPDATE, UPDATE_NONFASTFORWARD -> of(MirrorFilter.UpdateType.UPDATE);
        case CREATE -> of(MirrorFilter.UpdateType.CREATE);
        case DELETE -> of(MirrorFilter.UpdateType.DELETE);
        default -> empty();
      };
    }
  }

  static class ProgressMonitorAdapter extends EmptyProgressMonitor {

    private final MirrorCommandBuilder.LogCallback callback;

    private int currentTotal;
    private int currentCount;

    ProgressMonitorAdapter(MirrorCommandBuilder.LogCallback callback) {
      this.callback = callback;
    }

    @Override
    public void beginTask(String title, int totalWork) {
      currentTotal = totalWork;
      currentCount = 0;
      callback.stepStarted(title, totalWork);
    }

    @Override
    public void endTask() {
      callback.currentStepFinished();
    }

    @Override
    public void update(int completed) {
      currentCount += completed;
      if (currentTotal == 0) {
        return;
      }
      callback.currentStepProgressed(currentCount);
    }
  }

  private interface RefUpdateConsumer {
    void accept(GitMirrorRefUpdate refUpdate) throws IOException;
  }

  static class DefaultBranchSelector {
    private final String initialDefaultBranch;
    private final Set<String> remainingBranches;

    private boolean changed = false;

    DefaultBranchSelector(String initialDefaultBranch, Collection<String> initialBranches) {
      this.initialDefaultBranch = initialBranches.isEmpty() ? null : initialDefaultBranch;
      this.remainingBranches = new HashSet<>(initialBranches);
    }

    public DefaultBranchSelector(Git git) {
      this(getInitialDefaultBranch(git), getBranches(git));
    }

    private static Collection<String> getBranches(Git git) {
      Set<String> allBranches = new HashSet<>();
      try {
        git.getRepository()
          .getRefDatabase()
          .getRefsByPrefix("refs/heads")
          .stream()
          .map(Ref::getName)
          .map(ref -> ref.substring("refs/heads/".length()))
          .forEach(allBranches::add);
        git.getRepository()
          .getRefDatabase()
          .getRefsByPrefix("refs/remotes/origin")
          .stream()
          .map(Ref::getName)
          .map(ref -> ref.substring("refs/remotes/origin/".length()))
          .forEach(allBranches::add);
      } catch (IOException e) {
        throw new InternalRepositoryException(emptyList(), "Could not read existing branches for working copy of mirror", e);
      }
      return allBranches;
    }

    private static String getInitialDefaultBranch(Git git) {
      try {
        return git.getRepository().getBranch();
      } catch (IOException e) {
        throw new InternalRepositoryException(emptyList(), "Could not read current branch for working copy of mirror", e);
      }
    }

    public void accepted(RefType refType, String ref) {
      changed = true;
      if (refType == RefType.BRANCH) {
        remainingBranches.add(ref);
      }
    }

    public void deleted(RefType refType, String ref) {
      changed = true;
      if (refType == RefType.BRANCH) {
        remainingBranches.remove(ref);
      }
    }

    public boolean isChanged() {
      return changed;
    }

    public Optional<String> newDefaultBranch(String sourceDefaultBranch) {
      if (remainingBranches.contains(sourceDefaultBranch)) {
        return of(sourceDefaultBranch);
      }
      if (remainingBranches.contains(initialDefaultBranch)) {
        return of(initialDefaultBranch);
      }
      return of(remainingBranches.stream().sorted().findFirst().orElseThrow(() ->
        new IllegalStateException("No branch could be mirrored. A mirror without an accepted branch is not supported.")
      ));
    }
  }

  enum RefType {
    BRANCH("heads/", "branch"), TAG("tags/", "tag");

    private final String refPath;
    private final String typeForLog;

    RefType(String refPath, String typeForLog) {
      this.refPath = refPath;
      this.typeForLog = typeForLog;
    }
  }

  public interface Factory {
    MirrorCommand create(GitContext context);
  }

  static class MirrorLogWithCallback {
    private final List<String> log = new ArrayList<>();
    private final MirrorCommandBuilder.LogCallback callback;

    MirrorLogWithCallback(MirrorCommandBuilder.LogCallback callback) {
      this.callback = callback;
    }

    void add(String line) {
      log.add(line);
    }

    public List<String> getLog() {
      return Collections.unmodifiableList(log);
    }
  }
}
