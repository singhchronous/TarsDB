package io.tarsdb.sim;

import io.tarsdb.env.RandomSource;
import io.tarsdb.env.Storage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * An in-memory disk that forgets exactly what a real disk may forget in a crash (design 12.4; ADR 0025).
 *
 * <p>Every file has two versions: the <b>durable</b> bytes, which survive any crash, and the <b>current</b>
 * bytes, which reads see. Writes and truncations change only the current bytes and are remembered as a list
 * of <em>pending</em> operations. {@code sync} makes the current bytes durable. Directories work the same
 * way: creating, renaming, linking and deleting a name is pending until {@code syncDirectory}.
 *
 * <p>{@link #crash} decides what survives:
 *
 * <ul>
 *   <li>durable bytes and names always survive;
 *   <li>of each file's pending operations, a random prefix survives, and the first lost write may survive
 *       in part: cut at any byte, even mid-record. This is a torn write. Sometimes the cut-off part reads as
 *       zeros, as when a file's new length reached the disk but its data did not;
 *   <li>of each directory's pending changes, a random prefix survives, so a new file whose directory was
 *       never synced may vanish entirely.
 * </ul>
 *
 * <p>Two more faults can be switched on: a failed {@code sync}, which, like Linux, throws away the pending
 * data so that a later successful sync does not save it (design 7.7); and {@link #crashBeforeOperation},
 * which kills the process just before a chosen disk operation, so crashes land between a write and its sync.
 */
public final class SimDisk implements Storage {

    /**
     * Fault settings.
     *
     * @param zeroFillProbability chance that a torn write's lost part reads as zeros rather than being cut off
     * @param syncFailureProbability chance that any one file {@code sync} fails
     */
    public record Faults(double zeroFillProbability, double syncFailureProbability) {

        /** Torn writes only. */
        public static Faults none() {
            return new Faults(0, 0);
        }
    }

    // ---- The model ---------------------------------------------------------------------------------------

    /** A pending change to a file's bytes. */
    private sealed interface FileOp {
        record Write(long offset, byte[] bytes) implements FileOp {}

        record Truncate(long size) implements FileOp {}
    }

    /** A file's contents, which may have several names (hard links). */
    private static final class Inode {
        final long id;
        byte[] current = new byte[0];
        int currentLength;
        byte[] durable = new byte[0];
        final List<FileOp> pending = new ArrayList<>();

        Inode(long id) {
            this.id = id;
        }

        byte[] currentBytes() {
            return Arrays.copyOf(current, currentLength);
        }
    }

    /** What a name in a directory refers to. */
    private sealed interface Node {
        record File(Inode inode) implements Node {}

        record Directory(Dir dir) implements Node {}
    }

    /** A pending change to a directory's names. */
    private sealed interface DirOp {
        record Put(String name, Node node) implements DirOp {}

        record Remove(String name) implements DirOp {}

        record Rename(String from, String to) implements DirOp {}
    }

    private static final class Dir {
        TreeMap<String, Node> current = new TreeMap<>();
        TreeMap<String, Node> durable = new TreeMap<>();
        final List<DirOp> pending = new ArrayList<>();
    }

    private final RandomSource random;
    private Faults faults;
    private final Trace trace;
    private final Dir root = new Dir();
    private final List<Inode> inodes = new ArrayList<>();
    private final List<Dir> dirs = new ArrayList<>(List.of(root));
    private final TreeSet<String> locks = new TreeSet<>();
    private long syncFailuresInjected;
    private boolean crashTriggered;
    private long generation; // increases at every crash; handles from before it stop working
    private long crashCountdown; // 0 = no crash planned
    private long operations;
    private final String name; // starts every trace step

    public SimDisk(RandomSource random, Faults faults, Trace trace) {
        this(random, faults, trace, "");
    }

    /** A disk whose trace steps start with {@code name}, such as "disk 3: ", to tell machines apart. */
    public SimDisk(RandomSource random, Faults faults, Trace trace, String name) {
        this.random = random;
        this.faults = faults;
        this.trace = trace;
        this.name = name;
    }

    // ---- Fault control -----------------------------------------------------------------------------------

    /** Changes the fault settings from now on, for example to make the next sync fail. */
    public void setFaults(Faults faults) {
        this.faults = faults;
    }

    /**
     * Makes the process crash just before its {@code count}-th disk operation from now that changes anything
     * (write, sync, truncate, create, delete, rename, link, directory sync). The operation does not happen;
     * a {@link SimulatedCrash} is thrown instead. 0 cancels.
     */
    public void crashBeforeOperation(long count) {
        this.crashCountdown = count;
    }

    /** True once a crash planned by {@link #crashBeforeOperation} has happened, until {@link #crash}. */
    public boolean crashTriggered() {
        return crashTriggered;
    }

    /**
     * Applies a crash: decides what pending data survives, then makes the result durable. Every file handle
     * opened before the crash stops working, and every lock is released, as when a process dies.
     */
    public void crash() {
        generation++;
        crashCountdown = 0;
        crashTriggered = false;
        locks.clear();
        for (Inode inode : inodes) {
            crashFile(inode);
        }
        for (Dir dir : dirs) {
            int keep = random.nextInt(dir.pending.size() + 1);
            TreeMap<String, Node> survived = new TreeMap<>(dir.durable);
            for (DirOp op : dir.pending.subList(0, keep)) {
                apply(survived, op);
            }
            dir.durable = survived;
            dir.current = new TreeMap<>(survived);
            dir.pending.clear();
            trace.record(name + "crash dir kept " + keep);
        }
    }

    private void crashFile(Inode inode) {
        int keep = random.nextInt(inode.pending.size() + 1);
        byte[] survived = inode.durable;
        for (FileOp op : inode.pending.subList(0, keep)) {
            survived = apply(survived, op);
        }
        // The first lost write may have reached the disk in part: a torn write.
        if (keep < inode.pending.size()
                && inode.pending.get(keep) instanceof FileOp.Write write
                && random.chance(0.5)) {
            int cut = random.nextInt(write.bytes().length + 1);
            byte[] partial;
            if (random.chance(faults.zeroFillProbability())) {
                partial = Arrays.copyOf(Arrays.copyOf(write.bytes(), cut), write.bytes().length); // tail reads 0
            } else {
                partial = Arrays.copyOf(write.bytes(), cut);
            }
            survived = apply(survived, new FileOp.Write(write.offset(), partial));
        }
        inode.durable = survived;
        inode.current = survived.clone();
        inode.currentLength = survived.length;
        inode.pending.clear();
        trace.record(name + "crash inode " + inode.id + " kept " + keep + " length " + survived.length);
    }

    /** Flips one bit of a file's durable (and current) contents: silent corruption for checksums to catch. */
    public void flipBit(String path, long byteOffset, int bit) throws IOException {
        Inode inode = file(path);
        if (!inode.pending.isEmpty()) {
            throw new IllegalStateException("flip bits only in fully durable files: " + path);
        }
        inode.durable[(int) byteOffset] ^= (byte) (1 << bit);
        inode.current[(int) byteOffset] ^= (byte) (1 << bit);
        trace.record(name + "flip " + path + " " + byteOffset + " " + bit);
    }

    /**
     * How many fsyncs this disk has failed on purpose. The simulator checks it whenever the code under test
     * stops after a failure: no injected fault, no excuse (ADR 0031).
     */
    public long syncFailuresInjected() {
        return syncFailuresInjected;
    }

    /** True if every byte and name on the disk is durable: nothing a crash could lose. For tests. */
    public boolean isFullyDurable() {
        for (Inode inode : inodes) {
            if (!inode.pending.isEmpty()) {
                return false;
            }
        }
        for (Dir dir : dirs) {
            if (!dir.pending.isEmpty()) {
                return false;
            }
        }
        return true;
    }

    // ---- Storage ----------------------------------------------------------------------------------------

    @Override
    public WritableFile create(String path) throws IOException {
        mutation("create " + path);
        Dir parent = parentDir(path);
        String name = name(path);
        if (parent.current.containsKey(name)) {
            throw new IOException("already exists: " + path);
        }
        Inode inode = new Inode(inodes.size() + 1L);
        inodes.add(inode);
        change(parent, new DirOp.Put(name, new Node.File(inode)));
        return new SimWritableFile(path, inode, generation);
    }

    @Override
    public WritableFile openAppend(String path) throws IOException {
        trace.record(name + "openAppend " + path);
        return new SimWritableFile(path, file(path), generation);
    }

    @Override
    public ReadableFile openRead(String path) throws IOException {
        trace.record(name + "openRead " + path);
        return new SimReadableFile(file(path), generation);
    }

    @Override
    public boolean exists(String path) throws IOException {
        if (path.isEmpty()) {
            return true;
        }
        Dir parent = lookupDir(parentPath(path));
        return parent != null && parent.current.containsKey(name(path));
    }

    @Override
    public long size(String path) throws IOException {
        return file(path).currentLength;
    }

    @Override
    public List<String> list(String directory) throws IOException {
        return List.copyOf(dir(directory).current.keySet()); // a TreeMap: already sorted
    }

    @Override
    public void createDirectory(String directory) throws IOException {
        mutation("mkdir " + directory);
        Dir parent = parentDir(directory);
        String name = name(directory);
        if (parent.current.containsKey(name)) {
            throw new IOException("already exists: " + directory);
        }
        Dir dir = new Dir();
        dirs.add(dir);
        change(parent, new DirOp.Put(name, new Node.Directory(dir)));
    }

    @Override
    public void rename(String from, String to) throws IOException {
        mutation("rename " + from + " " + to);
        Dir fromDir = parentDir(from);
        Dir toDir = parentDir(to);
        Node node = fromDir.current.get(name(from));
        if (node == null) {
            throw new IOException("no such file or directory: " + from);
        }
        if (node instanceof Node.Directory && toDir.current.containsKey(name(to))) {
            throw new IOException("cannot rename a directory over an existing name: " + to);
        }
        if (fromDir == toDir) {
            change(fromDir, new DirOp.Rename(name(from), name(to))); // one change: atomic in a crash
        } else {
            change(toDir, new DirOp.Put(name(to), node));
            change(fromDir, new DirOp.Remove(name(from)));
        }
    }

    @Override
    public void link(String existing, String newPath) throws IOException {
        mutation("link " + existing + " " + newPath);
        Inode inode = file(existing);
        Dir parent = parentDir(newPath);
        if (parent.current.containsKey(name(newPath))) {
            throw new IOException("already exists: " + newPath);
        }
        change(parent, new DirOp.Put(name(newPath), new Node.File(inode)));
    }

    @Override
    public void delete(String path) throws IOException {
        mutation("delete " + path);
        Dir parent = parentDir(path);
        Node node = parent.current.get(name(path));
        if (node == null) {
            throw new IOException("no such file: " + path);
        }
        if (node instanceof Node.Directory(Dir dir) && !dir.current.isEmpty()) {
            throw new IOException("directory not empty: " + path);
        }
        change(parent, new DirOp.Remove(name(path)));
    }

    @Override
    public void syncDirectory(String directory) throws IOException {
        mutation("syncdir " + directory);
        Dir dir = dir(directory);
        for (DirOp op : dir.pending) {
            apply(dir.durable, op);
        }
        dir.pending.clear();
    }

    @Override
    public Lock lock(String path) throws IOException {
        if (locks.contains(path)) {
            throw new IOException("lock held by another process: " + path);
        }
        if (!exists(path)) {
            create(path).close();
        }
        locks.add(path);
        long lockGeneration = generation;
        return () -> {
            if (lockGeneration == generation) {
                locks.remove(path);
            }
        };
    }

    // ---- File handles -----------------------------------------------------------------------------------

    private final class SimWritableFile implements WritableFile {
        private final String path;
        private final Inode inode;
        private final long handleGeneration;
        private boolean closed;

        SimWritableFile(String path, Inode inode, long handleGeneration) {
            this.path = path;
            this.inode = inode;
            this.handleGeneration = handleGeneration;
        }

        @Override
        public void write(byte[] data, int offset, int length) throws IOException {
            check();
            mutation("write " + path + " " + length);
            put(inode.currentLength, data, offset, length);
        }

        @Override
        public void writeAt(long position, byte[] data, int offset, int length) throws IOException {
            check();
            mutation("write " + path + " at " + position + " " + length);
            if (position < 0 || position > Integer.MAX_VALUE - length) {
                throw new IOException("write at " + position + " is outside a simulated file");
            }
            put((int) position, data, offset, length);
        }

        /** One pending write at {@code position}, and the current bytes as reads see them. */
        private void put(int position, byte[] data, int offset, int length) {
            byte[] bytes = Arrays.copyOfRange(data, offset, offset + length);
            inode.pending.add(new FileOp.Write(position, bytes));
            int newLength = Math.max(inode.currentLength, position + length);
            if (newLength > inode.current.length) {
                inode.current = Arrays.copyOf(inode.current, Math.max(newLength, inode.current.length * 2));
            }
            if (position > inode.currentLength) {
                // A gap reads as zeros; the array may still hold bytes from before a truncate.
                Arrays.fill(inode.current, inode.currentLength, position, (byte) 0);
            }
            System.arraycopy(bytes, 0, inode.current, position, length);
            inode.currentLength = newLength;
        }

        @Override
        public void sync(boolean includeMetadata) throws IOException {
            check();
            mutation("sync " + path);
            if (random.chance(faults.syncFailureProbability())) {
                // Like Linux after a failed fsync: the unwritten pages are marked clean and dropped from the
                // list of work, so they will never be written, though reads still see them (design 7.7).
                inode.pending.clear();
                syncFailuresInjected++;
                trace.record(name + "sync failed " + path);
                throw new IOException("simulated fsync failure: " + path);
            }
            for (FileOp op : inode.pending) {
                inode.durable = apply(inode.durable, op);
            }
            inode.pending.clear();
        }

        @Override
        public void truncate(long size) throws IOException {
            check();
            mutation("truncate " + path + " " + size);
            if (size < 0 || size > inode.currentLength) {
                throw new IOException("truncate to " + size + " but file has " + inode.currentLength + " bytes");
            }
            inode.pending.add(new FileOp.Truncate(size));
            inode.currentLength = (int) size;
        }

        @Override
        public long size() throws IOException {
            check();
            return inode.currentLength;
        }

        @Override
        public void close() {
            closed = true;
        }

        private void check() throws IOException {
            if (handleGeneration != generation) {
                throw new IllegalStateException("file handle used after the process crashed: " + path);
            }
            if (closed) {
                throw new IOException("file is closed: " + path);
            }
        }
    }

    private final class SimReadableFile implements ReadableFile {
        private final Inode inode;
        private final long handleGeneration;

        SimReadableFile(Inode inode, long handleGeneration) {
            this.inode = inode;
            this.handleGeneration = handleGeneration;
        }

        @Override
        public int read(long position, byte[] destination, int offset, int length) {
            if (handleGeneration != generation) {
                throw new IllegalStateException("file handle used after the process crashed");
            }
            if (position >= inode.currentLength) {
                return -1;
            }
            int count = (int) Math.min(length, inode.currentLength - position);
            System.arraycopy(inode.current, (int) position, destination, offset, count);
            return count;
        }

        @Override
        public long size() {
            return inode.currentLength;
        }

        @Override
        public void close() {}
    }

    // ---- Helpers ----------------------------------------------------------------------------------------

    /** Counts a disk operation that changes something, and crashes first if one is planned here. */
    private void mutation(String description) {
        operations++;
        trace.record(name + description);
        if (crashCountdown > 0 && --crashCountdown == 0) {
            crashTriggered = true;
            throw new SimulatedCrash("before disk operation " + operations + " (" + description + ")");
        }
    }

    private static void change(Dir dir, DirOp op) {
        apply(dir.current, op);
        dir.pending.add(op);
    }

    private static void apply(TreeMap<String, Node> names, DirOp op) {
        switch (op) {
            case DirOp.Put put -> names.put(put.name(), put.node());
            case DirOp.Remove remove -> names.remove(remove.name());
            case DirOp.Rename rename -> {
                Node node = names.remove(rename.from());
                if (node != null) {
                    names.put(rename.to(), node);
                }
            }
        }
    }

    private static byte[] apply(byte[] contents, FileOp op) {
        return switch (op) {
            case FileOp.Write write -> {
                long end = write.offset() + write.bytes().length;
                // A write past the end leaves a gap of zeros, as happens when an earlier write was lost.
                byte[] result = Arrays.copyOf(contents, (int) Math.max(contents.length, end));
                System.arraycopy(write.bytes(), 0, result, (int) write.offset(), write.bytes().length);
                yield result;
            }
            case FileOp.Truncate truncate -> Arrays.copyOf(contents, (int) Math.min(contents.length, truncate.size()));
        };
    }

    private Inode file(String path) throws IOException {
        Node node = parentDir(path).current.get(name(path));
        if (node instanceof Node.File(Inode inode)) {
            return inode;
        }
        throw new IOException("no such file: " + path);
    }

    private Dir dir(String path) throws IOException {
        Dir dir = lookupDir(path);
        if (dir == null) {
            throw new IOException("no such directory: " + path);
        }
        return dir;
    }

    private Dir parentDir(String path) throws IOException {
        if (path.isEmpty() || path.startsWith("/") || path.endsWith("/") || path.contains("..")) {
            throw new IllegalArgumentException("bad path: '" + path + "'");
        }
        return dir(parentPath(path));
    }

    /** The directory at {@code path} as reads see it, or null if there is none. */
    private Dir lookupDir(String path) {
        Dir dir = root;
        if (path.isEmpty()) {
            return dir;
        }
        for (String part : path.split("/", -1)) {
            if (!(dir.current.get(part) instanceof Node.Directory(Dir child))) {
                return null;
            }
            dir = child;
        }
        return dir;
    }

    private static String parentPath(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? "" : path.substring(0, slash);
    }

    private static String name(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }
}
