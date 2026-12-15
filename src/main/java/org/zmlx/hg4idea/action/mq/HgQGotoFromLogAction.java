/*
 * Copyright 2000-2015 JetBrains s.r.o.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.zmlx.hg4idea.action.mq;

import consulo.application.progress.ProgressIndicator;
import consulo.application.progress.Task;
import consulo.project.Project;
import consulo.ui.annotation.RequiredUIAccess;
import consulo.ui.ex.action.AnActionEvent;
import consulo.util.collection.ContainerUtil;
import consulo.versionControlSystem.log.Hash;
import consulo.versionControlSystem.log.VcsFullCommitDetails;
import consulo.versionControlSystem.log.VcsLog;
import jakarta.annotation.Nonnull;
import org.zmlx.hg4idea.HgNameWithHashInfo;
import org.zmlx.hg4idea.HgVcsMessages;
import org.zmlx.hg4idea.command.mq.HgQGotoCommand;
import org.zmlx.hg4idea.command.mq.HgQPopCommand;
import org.zmlx.hg4idea.repo.HgRepository;

import java.util.List;

public class HgQGotoFromLogAction extends HgMqAppliedPatchAction {
    protected void actionPerformed(@Nonnull HgRepository repository, @Nonnull VcsFullCommitDetails commit) {
        Project project = repository.getProject();
        List<Hash> parents = commit.getParents();
        Hash parentHash = parents.isEmpty() ? null : parents.get(0);

        HgNameWithHashInfo parentPatchName =
            ContainerUtil.find(repository.getMQAppliedPatches(), info -> info.getHash().equals(parentHash));
        new Task.Backgroundable(
            project,
            parentPatchName != null
                ? HgVcsMessages.message("hg4idea.mq.progress.goto", parentPatchName)
                : HgVcsMessages.message("hg4idea.mq.progress.pop")
        ) {
            @Override
            public void run(@Nonnull ProgressIndicator indicator) {
                if (parentPatchName != null) {
                    new HgQGotoCommand(repository).executeInCurrentThread(parentPatchName.getName());
                }
                else {
                    new HgQPopCommand(repository).executeInCurrentThread();
                }
            }

            @Override
            @RequiredUIAccess
            public void onSuccess() {
                HgShowUnAppliedPatchesAction.showUnAppliedPatches(project, repository);
            }
        }.queue();
    }

    @Override
    protected void actionPerformed(@Nonnull HgRepository repository, @Nonnull Hash commit) {
        throw new UnsupportedOperationException();
    }

    @Override
    @RequiredUIAccess
    public void actionPerformed(@Nonnull AnActionEvent e) {
        Project project = e.getRequiredData(Project.KEY);
        VcsLog log = e.getRequiredData(VcsLog.KEY);

        log.requestSelectedDetails(
            selectedDetails -> {
                VcsFullCommitDetails fullCommitDetails = ContainerUtil.getFirstItem(selectedDetails);

                assert fullCommitDetails != null;
                HgRepository repository = getRepositoryForRoot(project, fullCommitDetails.getRoot());
                assert repository != null;

                actionPerformed(repository, fullCommitDetails);
            },
            null
        );
    }
}
