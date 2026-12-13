// Copyright 2000-2025 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.inMemory;

import consulo.component.ProcessCanceledException;
import consulo.logging.Logger;
import consulo.project.Project;
import consulo.versionControlSystem.VcsException;
import consulo.virtualFileSystem.VirtualFile;
import git4idea.checkin.GitCheckinEnvironment;
import git4idea.commands.Git;
import git4idea.commands.GitBinaryHandler;
import git4idea.commands.GitCommand;
import git4idea.commands.GitCommandResult;
import git4idea.commands.GitHandlerInputProcessorUtil;
import git4idea.commands.GitLineHandler;
import git4idea.commands.GitObjectType;
import git4idea.config.gpg.GitGpgConfigUtils;
import git4idea.inMemory.objects.GitObject;
import git4idea.inMemory.objects.Oid;
import git4idea.repo.GitRepository;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Manages Git objects with in-memory caching.
 * Interacts with the repository using Git plumbing commands.
 * <p>
 * Each instance is intended for a single operation.
 */
public class GitObjectRepository {
    private static final Logger LOG = Logger.getInstance(GitObjectRepository.class);

    private final GitRepository myRepository;

    private final Map<Oid, GitObject> myObjectCache = new HashMap<>();

    private final int myOidByteSize;

    private GitObject.@Nullable Tree myEmptyTree;

    public GitObjectRepository(GitRepository repository) {
        myRepository = repository;
        myOidByteSize = repository.getObjectFormat().getHexSize() / 2;
    }

    public GitRepository getRepository() {
        return myRepository;
    }

    public GitObject.Tree getEmptyTree() throws VcsException {
        GitObject.Tree emptyTree = myEmptyTree;
        if (emptyTree == null) {
            emptyTree = createTree(Map.of());
            myEmptyTree = emptyTree;
        }
        return emptyTree;
    }

    private @Nullable GitObject findObjectFromCache(Oid oid) {
        return myObjectCache.get(oid);
    }

    private void cacheObject(GitObject obj) {
        myObjectCache.putIfAbsent(obj.getOid(), obj);
    }

    public void clearCache() {
        myObjectCache.clear();
    }

    public GitObject.Commit findCommit(Oid oid) throws VcsException {
        GitObject obj = findObjectFromCache(oid);
        if (obj == null) {
            obj = loadObjectFromDisk(oid, GitObjectType.COMMIT);
        }
        if (!(obj instanceof GitObject.Commit commit)) {
            throw new IllegalArgumentException("Object " + oid + " is not a commit");
        }
        return commit;
    }

    public GitObject.Tree findTree(Oid oid) throws VcsException {
        GitObject obj = findObjectFromCache(oid);
        if (obj == null) {
            obj = loadObjectFromDisk(oid, GitObjectType.TREE);
        }
        if (!(obj instanceof GitObject.Tree tree)) {
            throw new IllegalArgumentException("Object " + oid + " is not a tree");
        }
        return tree;
    }

    public GitObject.Blob findBlob(Oid oid) throws VcsException {
        GitObject obj = findObjectFromCache(oid);
        if (obj == null) {
            obj = loadObjectFromDisk(oid, GitObjectType.BLOB);
        }
        if (!(obj instanceof GitObject.Blob blob)) {
            throw new IllegalArgumentException("Object " + oid + " is not a blob");
        }
        return blob;
    }

    public GitObject.Commit createCommit(
        byte[] body,
        Oid oid,
        GitObject.Commit.Author author,
        GitObject.Commit.Author committer,
        List<Oid> parentsOids,
        Oid treeOid,
        byte[] message,
        byte @Nullable [] gpgSignature
    ) {
        GitObject.Commit commit = new GitObject.Commit(body, oid, author, committer, parentsOids, treeOid, message, gpgSignature);
        cacheObject(commit);
        return commit;
    }

    public GitObject.Tree createTree(byte[] body, Oid oid, Map<GitObject.Tree.FileName, GitObject.Tree.Entry> entries) {
        GitObject.Tree tree = new GitObject.Tree(body, oid, entries);
        cacheObject(tree);
        return tree;
    }

    public GitObject.Tree createTree(Map<GitObject.Tree.FileName, GitObject.Tree.Entry> entries) throws VcsException {
        byte[] body = GitObject.Tree.buildBody(entries);
        Oid oid = fetchOid(GitObjectType.TREE, body);
        GitObject.Tree tree = new GitObject.Tree(body, oid, entries);
        cacheObject(tree);
        return tree;
    }

    public GitObject.Blob createBlob(byte[] content, Oid oid) {
        GitObject.Blob blob = new GitObject.Blob(content, oid);
        cacheObject(blob);
        return blob;
    }

    public GitObject.Blob createBlob(byte[] content) throws VcsException {
        Oid oid = fetchOid(GitObjectType.BLOB, content);
        GitObject.Blob blob = new GitObject.Blob(content, oid);
        cacheObject(blob);
        return blob;
    }

    /**
     * All dependent objects should be already persisted to the Git repository
     * Creates commit in Git and returns its OID but doesn't construct it in memory
     */
    public Oid commitTree(
        Oid treeOid,
        List<Oid> parentsOids,
        byte[] message,
        GitObject.Commit.@Nullable Author author
    ) throws VcsException {
        LOG.debug("Starting commitTree operation: treeOid=" + treeOid + ", parents=" + parentsOids);
        Project project = myRepository.getProject();
        VirtualFile root = myRepository.getRoot();

        String formattedMessage = GitCommitMessageFormatter.format(project, root, new String(message, StandardCharsets.UTF_8));
        Path messageFile;
        try {
            messageFile = GitCheckinEnvironment.createCommitMessageFile(project, root, formattedMessage);
        }
        catch (ProcessCanceledException e) {
            throw e;
        }
        catch (IOException e) {
            LOG.warn("Couldn't create message file", e);
            throw new UncheckedIOException(e);
        }

        GitLineHandler handler = new GitLineHandler(project, root, GitCommand.COMMIT_TREE);
        handler.setSilent(true);
        for (Oid parentOid : parentsOids) {
            handler.addParameters("-p", parentOid.hex());
        }
        if (author != null) {
            handler.addCustomEnvironmentVariable("GIT_AUTHOR_NAME", author.getName());
            handler.addCustomEnvironmentVariable("GIT_AUTHOR_EMAIL", author.getEmail());
            handler.addCustomEnvironmentVariable("GIT_AUTHOR_DATE", author.getTimestamp());
        }
        if (GitGpgConfigUtils.isGpgSignEnabledCached(myRepository)) {
            handler.addParameters("--gpg-sign");
        }
        handler.addParameters("-F");
        handler.addAbsoluteFile(messageFile);
        handler.addParameters(treeOid.hex());

        if (formattedMessage.isEmpty()) { // in this case git will ignore -F and read message from stdin
            handler.setInputProcessor(GitHandlerInputProcessorUtil.redirectStream(new ByteArrayInputStream(new byte[0])));
        }

        Oid oid = Oid.fromHex(Git.getInstance().runCommand(handler).getOutputOrThrow());
        LOG.debug("Successfully created commit: " + oid);
        return oid;
    }

    public Oid commitTree(Oid treeOid, List<Oid> parentsOids, byte[] message) throws VcsException {
        return commitTree(treeOid, parentsOids, message, null);
    }

    public Oid commitTreeWithOverrides(
        GitObject.Commit commit,
        @Nullable Oid treeOid,
        @Nullable List<Oid> parentsOids,
        byte @Nullable [] message,
        GitObject.Commit.@Nullable Author author
    ) throws VcsException {
        Oid newTree = treeOid != null ? treeOid : commit.getTreeOid();
        List<Oid> newParents = parentsOids != null ? parentsOids : commit.getParentsOids();
        byte[] newMessage = message != null ? message : commit.getMessage();
        GitObject.Commit.Author newAuthor = author != null ? author : commit.getAuthor();
        return commitTree(newTree, newParents, newMessage, newAuthor);
    }

    /**
     * Computes the OID that Git would assign to the corresponding object.
     * Does not persist the object to the repository
     */
    public Oid fetchOid(GitObjectType type, byte[] body) throws VcsException {
        GitLineHandler handler = new GitLineHandler(myRepository.getProject(), myRepository.getRoot(), GitCommand.HASH_OBJECT);
        handler.setSilent(true);
        handler.addParameters("-t", type.getTag());
        handler.addParameters("--stdin");
        handler.setInputProcessor(GitHandlerInputProcessorUtil.redirectStream(new ByteArrayInputStream(body)));
        String hash = Git.getInstance().runCommand(handler).getOutputOrThrow();

        return Oid.fromHex(hash);
    }

    public void persistObject(GitObject obj) throws VcsException {
        if (obj.isPersisted()) {
            return;
        }

        for (Oid oid : obj.getDependencies()) {
            GitObject dependency = findObjectFromCache(oid);
            if (dependency != null) {
                persistObject(dependency);
            }
        }

        try {
            GitLineHandler handler = new GitLineHandler(myRepository.getProject(), myRepository.getRoot(), GitCommand.HASH_OBJECT);
            handler.setSilent(true);
            handler.addParameters("-t", obj.getType().getTag(), "-w", "--stdin");
            handler.setInputProcessor(GitHandlerInputProcessorUtil.redirectStream(new ByteArrayInputStream(obj.getBody())));

            Oid newOid = Oid.fromHex(Git.getInstance().runCommand(handler).getOutputOrThrow());
            if (!newOid.equals(obj.getOid())) {
                throw new IllegalStateException("Computed by git OID " + newOid + " does not match expected OID " + obj.getOid());
            }

            obj.setPersisted(true);
        }
        catch (ProcessCanceledException e) {
            throw e;
        }
        catch (VcsException | RuntimeException e) {
            LOG.error("Failed to persist object " + obj.getOid(), e);
            throw e;
        }
    }

    /**
     * Object should be persisted to the repository
     */
    private GitObjectType fetchObjectType(Oid oid) {
        GitObjectType type = Git.getInstance().getObjectTypeEnum(myRepository, oid.hex());
        if (type == null) {
            throw new IllegalArgumentException("Unknown git object type");
        }
        return type;
    }

    private GitObject loadObjectFromDisk(Oid oid, @Nullable GitObjectType expectedType) throws VcsException {
        try {
            GitObjectType type = expectedType != null ? expectedType : fetchObjectType(oid);

            GitBinaryHandler bodyHandler = new GitBinaryHandler(myRepository.getProject(), myRepository.getRoot(), GitCommand.CAT_FILE);
            bodyHandler.setSilent(true);
            bodyHandler.addParameters(type.getTag(), oid.hex());

            byte[] body = bodyHandler.run();

            GitObject obj = switch (type) {
                case COMMIT -> {
                    LOG.debug("Parsing commit object: " + oid);
                    GitObject.Commit.ParsedData parsedData = GitObject.Commit.parseBody(body);
                    yield createCommit(
                        body,
                        oid,
                        parsedData.author(),
                        parsedData.committer(),
                        parsedData.parentsOids(),
                        parsedData.treeOid(),
                        parsedData.message(),
                        parsedData.gpgSignature()
                    );
                }
                case TREE -> {
                    LOG.debug("Parsing tree object: " + oid);
                    Map<GitObject.Tree.FileName, GitObject.Tree.Entry> entries = GitObject.Tree.parseBody(body, myOidByteSize);
                    yield createTree(body, oid, entries);
                }
                case BLOB -> createBlob(body, oid);
            };

            obj.setPersisted(true);
            LOG.debug("Successfully loaded object: " + oid + " (" + obj.getType() + ")");
            return obj;
        }
        catch (ProcessCanceledException e) {
            throw e;
        }
        catch (VcsException | RuntimeException e) {
            LOG.error("Failed to load object " + oid + " from git", e);
            throw e;
        }
    }

    /**
     * Trees should be persisted on disk
     */
    public GitObject.Tree mergeTrees(GitObject.Tree ours, GitObject.Tree theirs, GitObject.Tree base) throws VcsException {
        GitLineHandler handler = new GitLineHandler(myRepository.getProject(), myRepository.getRoot(), GitCommand.MERGE_TREE);
        handler.setSilent(true);
        handler.addParameters("--merge-base=" + base.getOid());
        handler.addParameters(ours.getOid().hex(), theirs.getOid().hex());
        GitCommandResult result = Git.getInstance().runCommand(handler);
        if (result.getExitCode() == 1) {
            throw new MergeConflictException(result.getOutputAsJoinedString());
        }
        result.throwOnError();

        return findTree(Oid.fromHex(result.getOutputAsJoinedString()));
    }
}
