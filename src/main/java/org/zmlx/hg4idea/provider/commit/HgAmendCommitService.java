// Copyright 2000-2022 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package org.zmlx.hg4idea.provider.commit;

import consulo.annotation.component.ComponentScope;
import consulo.annotation.component.ServiceAPI;
import consulo.annotation.component.ServiceImpl;
import consulo.project.Project;
import consulo.versionControlSystem.distributed.commit.AmendCommitService;
import consulo.virtualFileSystem.VirtualFile;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.zmlx.hg4idea.HgVcs;
import org.zmlx.hg4idea.execution.HgCommandExecutor;
import org.zmlx.hg4idea.execution.HgCommandResult;

import java.util.List;
import java.util.Objects;

@Singleton
@ServiceAPI(ComponentScope.PROJECT)
@ServiceImpl
public class HgAmendCommitService extends AmendCommitService {
    @Inject
    public HgAmendCommitService(Project project) {
        super(project);
    }

    private HgVcs getVcs() {
        return Objects.requireNonNull(HgVcs.getInstance(myProject));
    }

    @Override
    public boolean isAmendCommitSupported() {
        return getVcs().getVersion().isAmendSupported();
    }

    @Override
    public boolean isAmendSpecificCommitSupported() {
        return false;
    }

    @Override
    public String getLastCommitMessage(VirtualFile root) {
        HgCommandExecutor commandExecutor = new HgCommandExecutor(myProject);
        List<String> args = List.of("-r", ".", "--template", "{desc}");
        HgCommandResult result = commandExecutor.executeInCurrentThread(root, "log", args);
        return result == null ? "" : result.getRawOutput();
    }
}
