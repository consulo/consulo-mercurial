// Copyright 2008-2010 Victor Iacoban
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software distributed under
// the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
// either express or implied. See the License for the specific language governing permissions and
// limitations under the License.
package org.zmlx.hg4idea.provider.commit;

import consulo.application.Application;
import consulo.disposer.Disposable;
import consulo.application.progress.ProgressIndicator;
import consulo.application.progress.Task;
import consulo.localize.LocalizeValue;
import consulo.mercurial.localize.HgLocalize;
import consulo.project.Project;
import consulo.ui.CheckBox;
import consulo.ui.Component;
import consulo.ui.MessageBoxes;
import consulo.ui.annotation.RequiredUIAccess;
import consulo.ui.layout.VerticalLayout;
import consulo.util.collection.ContainerUtil;
import consulo.versionControlSystem.FilePath;
import consulo.versionControlSystem.VcsException;
import consulo.versionControlSystem.change.*;
import consulo.versionControlSystem.checkin.CheckinEnvironment;
import consulo.versionControlSystem.checkin.CheckinProjectPanel;
import consulo.versionControlSystem.commit.AmendCommitAware;
import consulo.versionControlSystem.commit.AmendCommitHandler;
import consulo.versionControlSystem.commit.AmendCommitModeListener;
import consulo.versionControlSystem.commit.CommitToAmend;
import consulo.versionControlSystem.commit.EditedCommitDetails;
import consulo.versionControlSystem.commit.ToggleAmendCommitOption;
import consulo.versionControlSystem.distributed.DistributedVersionControlHelper;
import consulo.versionControlSystem.distributed.DvcsUtil;
import consulo.versionControlSystem.ui.RefreshableOnComponent;
import consulo.versionControlSystem.util.VcsUtil;
import consulo.virtualFileSystem.VirtualFile;
import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.zmlx.hg4idea.HgChange;
import org.zmlx.hg4idea.HgFile;
import org.zmlx.hg4idea.HgRevisionNumber;
import org.zmlx.hg4idea.HgVcs;
import org.zmlx.hg4idea.action.HgActionUtil;
import org.zmlx.hg4idea.command.*;
import org.zmlx.hg4idea.command.mq.HgQNewCommand;
import org.zmlx.hg4idea.execution.HgCommandException;
import org.zmlx.hg4idea.execution.HgCommandExecutor;
import org.zmlx.hg4idea.execution.HgCommandResult;
import org.zmlx.hg4idea.provider.HgCurrentBinaryContentRevision;
import org.zmlx.hg4idea.repo.HgRepository;
import org.zmlx.hg4idea.util.HgUtil;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;

import static org.zmlx.hg4idea.util.HgUtil.getRepositoryManager;

public class HgCheckinEnvironment implements CheckinEnvironment, AmendCommitAware {
    @Nonnull
    private final Project myProject;
    private boolean myShouldCommitSubrepos;

    public HgCheckinEnvironment(@Nonnull Project project) {
        myProject = project;
    }

    @Override
    @RequiredUIAccess
    public RefreshableOnComponent createAdditionalOptionsPanel(
        CheckinProjectPanel panel,
        BiConsumer<Object, Object> additionalDataConsumer
    ) {
        reset();
        return new HgCommitAdditionalComponent(myProject, panel, ToggleAmendCommitOption.isAmendCommitOptionSupported(panel, this));
    }

    private void reset() {
        myShouldCommitSubrepos = false;
    }

    @Override
    public String getDefaultMessageFor(FilePath[] filesToCheckin) {
        return null;
    }

    @Override
    public String getHelpId() {
        return null;
    }

    @Nonnull
    @Override
    public LocalizeValue getCheckinOperationName() {
        return HgLocalize.hg4ideaCommit();
    }

    @Override
    public boolean isAmendCommitSupported() {
        return getAmendService().isAmendCommitSupported();
    }

    @Override
    public boolean isAmendSpecificCommitSupported() {
        return getAmendService().isAmendSpecificCommitSupported();
    }

    @Override
    @Nullable
    public String getLastCommitMessage(@Nonnull VirtualFile root) {
        return getAmendService().getLastCommitMessage(root);
    }

    @Override
    public CompletableFuture<EditedCommitDetails> getAmendCommitDetails(VirtualFile root, CommitToAmend commitToAmend) {
        return getAmendService().getAmendCommitDetails(root, commitToAmend);
    }

    @Nonnull
    private HgAmendCommitService getAmendService() {
        return myProject.getInstance(HgAmendCommitService.class);
    }

    @Override
    @RequiredUIAccess
    public List<VcsException> commit(
        List<Change> changes,
        String preparedComment,
        @Nonnull CommitContext commitContext,
        Set<String> feedback
    ) {
        boolean mqNewPatch = HgMQNewExecutor.isMqNewPatch(commitContext);
        boolean closeBranch = HgCloseBranchExecutor.isCloseBranch(commitContext);

        List<VcsException> exceptions = new LinkedList<>();
        Map<HgRepository, Set<HgFile>> repositoriesMap = getFilesByRepository(changes);
        addRepositoriesWithoutChanges(repositoriesMap, HgCloseBranchExecutor.getCommitWithoutChangesRepositories(commitContext));
        CommitToAmend mode = commitContext.getCommitToAmend();
        boolean isAmend = !(mode instanceof CommitToAmend.None);
        for (Map.Entry<HgRepository, Set<HgFile>> entry : repositoriesMap.entrySet()) {
            HgRepository repo = entry.getKey();
            Set<HgFile> selectedFiles = entry.getValue();
            HgCommitTypeCommand command = mqNewPatch ? new HgQNewCommand(myProject, repo, preparedComment, isAmend) :
                new HgCommitCommand(myProject, repo, preparedComment, isAmend, closeBranch,
                    myShouldCommitSubrepos && !selectedFiles.isEmpty()
                );

            if (isMergeCommit(repo.getRoot())) {
                //partial commits are not allowed during merges
                //verifyResult that all changed files in the repo are selected
                //If so, commit the entire repository
                //If not, abort

                Set<HgFile> changedFilesNotInCommit = getChangedFilesNotInCommit(repo.getRoot(), selectedFiles);
                boolean partial = !changedFilesNotInCommit.isEmpty();


                if (partial) {
                    StringBuilder filesNotIncludedString = new StringBuilder();
                    for (HgFile hgFile : changedFilesNotInCommit) {
                        filesNotIncludedString.append("<li>");
                        filesNotIncludedString.append(hgFile.getRelativePath());
                        filesNotIncludedString.append("</li>");
                    }
                    if (!mayCommitEverything(filesNotIncludedString.toString())) {
                        //abort
                        return exceptions;
                    }
                    //firstly selected changes marked dirty in CommitHelper -> postRefresh, so we need to mark others
                    VcsDirtyScopeManager dirtyManager = VcsDirtyScopeManager.getInstance(myProject);
                    for (HgFile hgFile : changedFilesNotInCommit) {
                        dirtyManager.fileDirty(hgFile.toFilePath());
                    }
                }
                // else : all was included, or it was OK to commit everything,
                // so no need to set the files on the command, because then mercurial will complain
            }
            else {
                command.setFiles(selectedFiles);
            }
            try {
                command.executeInCurrentThread();
            }
            catch (HgCommandException e) {
                exceptions.add(new VcsException(e));
            }
            catch (VcsException e) {
                exceptions.add(e);
            }
        }

        // push if needed
        if (HgCommitAndPushExecutor.isPushAfterCommit(commitContext) && exceptions.isEmpty()) {
            List<HgRepository> preselectedRepositories = new ArrayList<>(repositoriesMap.keySet());
            Application application = myProject.getApplication();
            myProject.getUIAccess().giveLater(
                () -> {
                    DistributedVersionControlHelper helper = application.getInstance(DistributedVersionControlHelper.class);
                    helper.showPushDialog(myProject, preselectedRepositories, HgUtil.getCurrentRepository(myProject));
                },
                application.getDefaultModalityState()
            );
        }

        return exceptions;
    }

    private boolean isMergeCommit(VirtualFile repo) {
        return new HgWorkingCopyRevisionsCommand(myProject).parents(repo).size() > 1;
    }

    private Set<HgFile> getChangedFilesNotInCommit(VirtualFile repo, Set<HgFile> selectedFiles) {
        List<HgRevisionNumber> parents = new HgWorkingCopyRevisionsCommand(myProject).parents(repo);

        HgStatusCommand statusCommand =
            new HgStatusCommand.Builder(true).unknown(false).ignored(false).baseRevision(parents.get(0)).build(myProject);
        Set<HgChange> allChangedFilesInRepo = statusCommand.executeInCurrentThread(repo);

        Set<HgFile> filesNotIncluded = new HashSet<>();

        for (HgChange change : allChangedFilesInRepo) {
            HgFile beforeFile = change.beforeFile();
            HgFile afterFile = change.afterFile();
            if (!selectedFiles.contains(beforeFile)) {
                filesNotIncluded.add(beforeFile);
            }
            else if (!selectedFiles.contains(afterFile)) {
                filesNotIncluded.add(afterFile);
            }
        }
        return filesNotIncluded;
    }

    private boolean mayCommitEverything(String filesNotIncludedString) {
        Boolean commit = DvcsUtil.showAndWait(myProject, () -> MessageBoxes.okCancel()
            .title(HgLocalize.hg4ideaCommitPartialMergeTitle())
            .text(HgLocalize.hg4ideaCommitPartialMergeMessage(filesNotIncludedString))
            .showAsync(myProject));
        return Boolean.TRUE.equals(commit);
    }

    @Override
    public List<VcsException> scheduleMissingFileForDeletion(List<FilePath> files) {
        final List<HgFile> filesWithRoots = new ArrayList<>();
        for (FilePath filePath : files) {
            VirtualFile vcsRoot = VcsUtil.getVcsRootFor(myProject, filePath);
            if (vcsRoot == null) {
                continue;
            }
            filesWithRoots.add(new HgFile(vcsRoot, filePath));
        }
        new Task.Backgroundable(myProject, LocalizeValue.localizeTODO("Removing Files...")) {
            @Override
            public void run(@Nonnull ProgressIndicator indicator) {
                new HgRemoveCommand((Project) myProject).executeInCurrentThread(filesWithRoots);
            }
        }.queue();
        return null;
    }

    @Override
    public List<VcsException> scheduleUnversionedFilesForAddition(List<VirtualFile> files) {
        new HgAddCommand(myProject).addWithProgress(files);
        return null;
    }

    @Override
    public boolean keepChangeListAfterCommit(ChangeList changeList) {
        return false;
    }

    @Override
    public boolean isRefreshAfterCommitNeeded() {
        return false;
    }

    @Nonnull
    private Map<HgRepository, Set<HgFile>> getFilesByRepository(List<Change> changes) {
        Map<HgRepository, Set<HgFile>> result = new HashMap<>();
        for (Change change : changes) {
            ContentRevision afterRevision = change.getAfterRevision();
            ContentRevision beforeRevision = change.getBeforeRevision();

            if (afterRevision != null) {
                addFile(result, afterRevision);
            }
            if (beforeRevision != null) {
                addFile(result, beforeRevision);
            }
        }
        return result;
    }

    private void addFile(Map<HgRepository, Set<HgFile>> result, ContentRevision contentRevision) {
        FilePath filePath = contentRevision.getFile();
        // try to find repository from hgFile from change: to be able commit sub repositories as expected
        HgRepository repo = HgUtil.getRepositoryForFile(myProject, contentRevision instanceof HgCurrentBinaryContentRevision
            ? ((HgCurrentBinaryContentRevision) contentRevision).getRepositoryRoot()
            : ChangesUtil.findValidParentAccurately(filePath));
        if (repo == null) {
            return;
        }

        Set<HgFile> hgFiles = result.get(repo);
        if (hgFiles == null) {
            hgFiles = new HashSet<>();
            result.put(repo, hgFiles);
        }

        hgFiles.add(new HgFile(repo.getRoot(), filePath));
    }

    private void addRepositoriesWithoutChanges(
        @Nonnull Map<HgRepository, Set<HgFile>> repositoryMap,
        @Nonnull Collection<HgRepository> repositories
    ) {
        for (HgRepository repository : repositories) {
            if (!repositoryMap.keySet().contains(repository)) {
                repositoryMap.put(repository, Collections.<HgFile>emptySet());
            }
        }
    }

    /**
     * Commit options for hg
     */
    public class HgCommitAdditionalComponent implements RefreshableOnComponent, AmendCommitModeListener, Disposable {
        @Nonnull
        private final VerticalLayout myPanel;
        @Nonnull
        private final AmendCommitHandler myAmendHandler;
        @Nonnull
        private final CheckBox myCommitSubrepos;
        @Nullable
        private final ToggleAmendCommitOption myAmendOption;

        @RequiredUIAccess
        HgCommitAdditionalComponent(@Nonnull Project project, @Nonnull CheckinProjectPanel panel, boolean showAmendOption) {
            myAmendHandler = panel.getCommitWorkflowHandler().getAmendCommitHandler();

            myCommitSubrepos = CheckBox.create(HgLocalize.commitSubrepos());
            myCommitSubrepos.setToolTipText(HgLocalize.commitSubreposTooltip());
            Collection<HgRepository> repos = HgActionUtil.collectRepositoriesFromFiles(getRepositoryManager(myProject), panel.getRoots());
            myCommitSubrepos.setVisible(ContainerUtil.exists(repos, HgRepository::hasSubrepos));
            myCommitSubrepos.addValueListener(event -> updateAmendState(!Boolean.TRUE.equals(event.getValue())));

            myAmendOption = showAmendOption ? new ToggleAmendCommitOption(panel, this) : null;

            myAmendHandler.addAmendCommitModeListener(this, this);

            myPanel = VerticalLayout.create();
            if (myAmendOption != null) {
                myPanel.add(myAmendOption.getComponent());
            }
            myPanel.add(myCommitSubrepos);
        }

        @Override
        public void dispose() {
        }

        @Override
        @RequiredUIAccess
        public void amendCommitModeToggled() {
            updateCommitSubreposState();
        }

        @Override
        @RequiredUIAccess
        public void refresh() {
            restoreState();
        }

        @Override
        public void saveState() {
            myShouldCommitSubrepos = myCommitSubrepos.getValueOrError();
        }

        @Override
        @RequiredUIAccess
        public void restoreState() {
            updateCommitSubreposState();
        }

        @Nonnull
        @Override
        @RequiredUIAccess
        public Component getUIComponent() {
            return myPanel;
        }

        private boolean isAmend() {
            return !(myAmendHandler.getCommitToAmend() instanceof CommitToAmend.None);
        }

        @RequiredUIAccess
        private void updateCommitSubreposState() {
            boolean isAmendMode = isAmend();

            myCommitSubrepos.setEnabled(!isAmendMode);
            if (isAmendMode) {
                myCommitSubrepos.setValue(false);
            }
        }

        @RequiredUIAccess
        private void updateAmendState(boolean enable) {
            myAmendHandler.setAmendCommitModeTogglingEnabled(enable);
            if (myAmendOption != null) {
                myAmendOption.getComponent().setEnabled(enable);
            }
            if (!enable) {
                myAmendHandler.setCommitToAmend(CommitToAmend.None.INSTANCE);
            }
        }
    }
}
