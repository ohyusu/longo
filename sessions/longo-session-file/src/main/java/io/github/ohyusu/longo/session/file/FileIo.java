package io.github.ohyusu.longo.session.file;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.FileLockInterruptionException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/**
 * Concrete NIO boundaries for this owner; deliberately not an application SPI.
 */
class FileIo {
    enum Point {
        SOURCE_ATTRIBUTES,
        SOURCE_OPEN,
        SOURCE_READ,
        SOURCE_CLOSE,
        TEMP_CREATE,
        TEMP_OPEN,
        TEMP_WRITE,
        TEMP_FORCE,
        TEMP_CLOSE,
        ATOMIC_REPLACE,
        DIRECTORY_OPEN,
        DIRECTORY_FORCE,
        DIRECTORY_CLOSE,
        JVM_LOCK_ACQUIRE,
        LOCK_OPEN,
        LOCK_ACQUIRE,
        LOCK_RELEASE,
        LOCK_CLOSE,
        TEMP_DELETE
    }

    void before(Point point, Path path) throws IOException {}

    void after(Point point, Path path) throws IOException {}

    BasicFileAttributes attributes(Path path) throws IOException {
        before(Point.SOURCE_ATTRIBUTES, path);
        BasicFileAttributes result = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        after(Point.SOURCE_ATTRIBUTES, path);
        return result;
    }

    void openSource(Path path, Consumer<InputStream> acquired) throws IOException {
        before(Point.SOURCE_OPEN, path);
        acquired.accept(Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
        after(Point.SOURCE_OPEN, path);
    }

    int readSource(InputStream source, Path path, byte[] bytes, int offset, int length) throws IOException {
        before(Point.SOURCE_READ, path);
        int count = source.read(bytes, offset, length);
        after(Point.SOURCE_READ, path);
        return count;
    }

    void closeSource(InputStream source, Path path) throws IOException {
        before(Point.SOURCE_CLOSE, path);
        source.close();
        after(Point.SOURCE_CLOSE, path);
    }

    void createTemp(Path directory, String prefix, Consumer<Path> acquired) throws IOException {
        before(Point.TEMP_CREATE, directory);
        acquired.accept(Files.createTempFile(directory, prefix, ".jsonl.tmp"));
        after(Point.TEMP_CREATE, directory);
    }

    void openTemp(Path path, Consumer<FileChannel> acquired) throws IOException {
        before(Point.TEMP_OPEN, path);
        acquired.accept(FileChannel.open(path, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING));
        after(Point.TEMP_OPEN, path);
    }

    int writeTemp(FileChannel channel, Path path, ByteBuffer bytes) throws IOException {
        before(Point.TEMP_WRITE, path);
        int count = channel.write(bytes);
        after(Point.TEMP_WRITE, path);
        return count;
    }

    void forceTemp(FileChannel channel, Path path) throws IOException {
        before(Point.TEMP_FORCE, path);
        channel.force(true);
        after(Point.TEMP_FORCE, path);
    }

    void closeTemp(FileChannel channel, Path path) throws IOException {
        before(Point.TEMP_CLOSE, path);
        channel.close();
        after(Point.TEMP_CLOSE, path);
    }

    void atomicReplace(Path temporary, Path data) throws IOException {
        before(Point.ATOMIC_REPLACE, data);
        Files.move(temporary, data, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        after(Point.ATOMIC_REPLACE, data);
    }

    void openDirectory(Path path, Consumer<FileChannel> acquired) throws IOException {
        before(Point.DIRECTORY_OPEN, path);
        acquired.accept(FileChannel.open(path, StandardOpenOption.READ));
        after(Point.DIRECTORY_OPEN, path);
    }

    void forceDirectory(FileChannel channel, Path path) throws IOException {
        before(Point.DIRECTORY_FORCE, path);
        channel.force(true);
        after(Point.DIRECTORY_FORCE, path);
    }

    void closeDirectory(FileChannel channel, Path path) throws IOException {
        before(Point.DIRECTORY_CLOSE, path);
        channel.close();
        after(Point.DIRECTORY_CLOSE, path);
    }

    void openLock(Path path, Consumer<FileChannel> acquired) throws IOException {
        before(Point.LOCK_OPEN, path);
        acquired.accept(FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS));
        after(Point.LOCK_OPEN, path);
    }

    void acquireLock(FileChannel channel, Path path, Consumer<FileLock> acquired) throws IOException {
        before(Point.LOCK_ACQUIRE, path);
        // A blocking FileChannel.lock() closes the channel on interruption. Keep the
        // owning thread in control of close so it can confirm retirement on every exit.
        while (!Thread.currentThread().isInterrupted()) {
            FileLock lock = channel.tryLock();
            if (lock != null) {
                acquired.accept(lock);
                after(Point.LOCK_ACQUIRE, path);
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
        throw new FileLockInterruptionException();
    }

    void releaseLock(FileLock lock, Path path, Runnable confirmed) throws IOException {
        before(Point.LOCK_RELEASE, path);
        lock.release();
        confirmed.run();
        after(Point.LOCK_RELEASE, path);
    }

    void closeLock(FileChannel channel, Path path, Runnable confirmed) throws IOException {
        before(Point.LOCK_CLOSE, path);
        if (!channel.isOpen()) {
            throw new IOException("Lock channel retirement is unconfirmed");
        }
        channel.close();
        confirmed.run();
        after(Point.LOCK_CLOSE, path);
    }

    void deleteTemp(Path path) throws IOException {
        before(Point.TEMP_DELETE, path);
        Files.deleteIfExists(path);
        after(Point.TEMP_DELETE, path);
    }
}
