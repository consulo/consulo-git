// Copyright 2000-2024 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.cherrypick;

import consulo.util.dataholder.Key;
import git4idea.commands.GitLineEventDetector;
import org.jspecify.annotations.Nullable;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class GitLocalChangesConflictDetector implements GitLineEventDetector {
    private static final Pattern REGEX = Pattern.compile("would be overwritten by ([a-z-]+)", Pattern.CASE_INSENSITIVE);

    private boolean myDetected = false;
    private boolean myByMerge = false;

    @Override
    public boolean isDetected() {
        return myDetected;
    }

    public boolean isByMerge() {
        return myByMerge;
    }

    @Override
    public void onLineAvailable(@Nullable String line, @Nullable Key outputType) {
        if (line == null) {
            return;
        }

        Matcher matchResult = REGEX.matcher(line);
        if (!matchResult.find()) {
            return;
        }
        myDetected = true;
        myByMerge = matchResult.group(1).equals("merge");
    }

    @Override
    public void processTerminated(int exitCode) {
    }

    @Override
    public void startFailed(Throwable exception) {
    }
}
