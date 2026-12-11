// Copyright 2000-2025 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
/*
 * Copyright 2013-2026 consulo.io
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
package git4idea.applyChanges;

import consulo.application.util.HtmlChunk;
import consulo.git.localize.GitLocalize;
import consulo.localize.LocalizeValue;
import consulo.project.Project;
import consulo.util.lang.xml.XmlStringUtil;
import consulo.virtualFileSystem.VirtualFile;
import git4idea.commands.Git;
import git4idea.merge.GitConflictResolver;

import java.util.Collection;
import java.util.Set;

public class GitApplyChangesConflictResolver extends GitConflictResolver {
    public GitApplyChangesConflictResolver(
        Project project,
        VirtualFile root,
        String commitHash,
        String commitAuthor,
        String commitMessage,
        LocalizeValue operationName
    ) {
        super(
            project,
            Git.getInstance(),
            Set.of(root),
            createGitConflictResolverParams(project, commitHash, commitAuthor, commitMessage, operationName)
        );
    }

    @Override
    protected void notifyUnresolvedRemain() {
        /* we show a [possibly] compound notification after applying all commits.*/
    }

    private static Params createGitConflictResolverParams(
        Project project,
        String commitHash,
        String commitAuthor,
        String commitMessage,
        LocalizeValue operationName
    ) {
        return new Params()
            .setErrorNotificationTitle(GitLocalize.applyChangesOperationPerformedWithConflicts(operationName.capitalize()))
            .setMergeDialogCustomizer(new MergeDialogCustomizer(project, commitHash, commitAuthor, commitMessage, operationName));
    }

    // GitDefaultMergeDialogCustomizer is not ported, the platform MergeDialogCustomizer is used as the base
    private static class MergeDialogCustomizer extends consulo.versionControlSystem.merge.MergeDialogCustomizer {
        private final String myCommitHash;
        private final String myCommitAuthor;
        private final String myCommitMessage;
        private final LocalizeValue myOperationName;

        MergeDialogCustomizer(
            Project project,
            String commitHash,
            String commitAuthor,
            String commitMessage,
            LocalizeValue operationName
        ) {
            myCommitHash = commitHash;
            myCommitAuthor = commitAuthor;
            myCommitMessage = commitMessage;
            myOperationName = operationName;
        }

        @Override
        public String getMultipleFileMergeDescription(Collection<VirtualFile> files) {
            return XmlStringUtil.wrapInHtml(
                GitLocalize.applyConflictDialogDescriptionLabelText(
                    myOperationName,
                    HtmlChunk.raw(myCommitHash).wrapWith("code").toString(),
                    myCommitAuthor,
                    HtmlChunk.br() + HtmlChunk.raw(myCommitMessage).wrapWith("code").toString()
                ).get()
            );
        }
    }
}
