/*
 * JBoss, Home of Professional Open Source.
 *
 * Copyright 2014 Red Hat, Inc., and individual contributors
 * as indicated by the @author tags.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.jboss.logmanager.handlers;

import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.Flushable;
import java.io.Writer;
import java.lang.invoke.ConstantBootstraps;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.logging.ErrorManager;
import java.util.logging.Formatter;

import org.jboss.logmanager.ExtHandler;
import org.jboss.logmanager.ExtLogRecord;

/**
 * A handler which writes to any {@code Writer}.
 */
public class WriterHandler extends ExtHandler {
    /**
     * Maximum number of consecutive writes whose flush may be deferred to waiting writers.
     */
    private static final int MAX_COMBINED_FLUSHES = 64;
    /**
     * Handle for atomic updates to {@link #waitingWriters}.
     */
    private static final VarHandle waitingWritersHandle = ConstantBootstraps.fieldVarHandle(MethodHandles.lookup(),
            "waitingWriters", VarHandle.class, WriterHandler.class, int.class);

    private volatile boolean checkHeadEncoding = true;
    private volatile boolean checkTailEncoding = true;
    /**
     * The number of waiting writers that fell back to blocking on {@link #lock}.
     * Accessed via {@link #waitingWritersHandle} (not unused).
     *
     * @see #waitingWritersHandle
     */
    @SuppressWarnings("unused")
    private int waitingWriters;
    /**
     * The number of consecutive writes whose flush was deferred to a waiting writer.
     * Guarded by {@link #lock}.
     */
    private int skippedFlushes;
    private Writer writer;

    /**
     * Construct a new instance.
     */
    public WriterHandler() {
    }

    /**
     * {@inheritDoc}
     */
    protected void doPublish(final ExtLogRecord record) {
        // avoid reentrancy, which will generally cause a stack overflow
        if (lock.isHeldByCurrentThread()) {
            return;
        }
        final String formatted;
        final Formatter formatter = getFormatter();
        try {
            formatted = formatter.format(record);
        } catch (Exception ex) {
            reportError("Formatting error", ex, ErrorManager.FORMAT_FAILURE);
            return;
        }
        if (formatted.isEmpty()) {
            // nothing to write; don't bother
            return;
        }
        try {
            // Fast path: uncontended callers acquire the lock via tryLock() without updating waitingWriters.
            // Contended callers register in waitingWriters so the active writer can defer flushing to them.
            final boolean counted = !lock.tryLock();
            if (counted) {
                waitingWritersHandle.getAndAddAcquire(this, 1);
                try {
                    lock.lock();
                } catch (Throwable t) {
                    waitingWritersHandle.getAndAddRelease(this, -1);
                    throw t;
                }
            }
            boolean wrote = false;
            try {
                if (writer == null) {
                    // nothing to write to
                    return;
                }
                preWrite(record);
                // writer may have been changed by preWrite; re-check it
                final Writer writer = this.writer;
                if (writer == null) {
                    // nothing to write to
                    return;
                }
                writer.write(formatted);
                wrote = true;
            } finally {
                try {
                    final int remainingWaiters = counted
                            ? (int) waitingWritersHandle.getAndAddRelease(this, -1) - 1
                            : (int) waitingWritersHandle.getOpaque(this);
                    if (isAutoFlush()) {
                        if (wrote && (remainingWaiters == 0 || ++skippedFlushes >= MAX_COMBINED_FLUSHES)) {
                            skippedFlushes = 0;
                            flush();
                        } else if (!wrote && skippedFlushes > 0 && remainingWaiters == 0) {
                            // Earlier writers deferred flushing to us; flush silently so we do not mask
                            // any preWrite/write exception in OnlyOnceErrorManager.
                            skippedFlushes = 0;
                            final Writer w = this.writer;
                            if (w != null) {
                                try {
                                    w.flush();
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    }
                } finally {
                    lock.unlock();
                }
            }
        } catch (Exception ex) {
            reportError("Error writing log message", ex, ErrorManager.WRITE_FAILURE);
        }
    }

    /**
     * Execute any pre-write policy, such as file rotation. The write lock is held during this method, so make
     * it quick. The default implementation does nothing.
     *
     * @param record the record about to be logged
     */
    protected void preWrite(final ExtLogRecord record) {
        // do nothing by default
    }

    /**
     * Set the writer. The writer will then belong to this handler; when the handler is closed or a new writer is set,
     * this writer will be closed.
     *
     * @param writer the new writer, or {@code null} to disable logging
     */
    public void setWriter(final Writer writer) {
        checkAccess();
        Writer oldWriter = null;
        boolean ok = false;
        try {
            lock.lock();
            try {
                oldWriter = this.writer;
                if (oldWriter != null) {
                    writeTail(oldWriter);
                    safeFlush(oldWriter);
                }
                skippedFlushes = 0;
                if (writer != null) {
                    writeHead(this.writer = new BufferedWriter(writer));
                } else {
                    this.writer = null;
                }
                ok = true;
            } finally {
                lock.unlock();
            }
        } finally {
            safeClose(oldWriter);
            if (!ok)
                safeClose(writer);
        }
    }

    Writer getWriter() {
        assert lock.isHeldByCurrentThread();
        return writer;
    }

    /**
     * Determine whether head encoding checking is turned on.
     *
     * @return {@code true} to check and report head encoding problems, or {@code false} to ignore them
     */
    public boolean isCheckHeadEncoding() {
        return checkHeadEncoding;
    }

    /**
     * Establish whether head encoding checking is turned on.
     *
     * @param checkHeadEncoding {@code true} to check and report head encoding problems, or {@code false} to ignore them
     * @return this handler
     */
    public WriterHandler setCheckHeadEncoding(boolean checkHeadEncoding) {
        this.checkHeadEncoding = checkHeadEncoding;
        return this;
    }

    /**
     * Determine whether tail encoding checking is turned on.
     *
     * @return {@code true} to check and report tail encoding problems, or {@code false} to ignore them
     */
    public boolean isCheckTailEncoding() {
        return checkTailEncoding;
    }

    /**
     * Establish whether tail encoding checking is turned on.
     *
     * @param checkTailEncoding {@code true} to check and report tail encoding problems, or {@code false} to ignore them
     * @return this handler
     */
    public WriterHandler setCheckTailEncoding(boolean checkTailEncoding) {
        this.checkTailEncoding = checkTailEncoding;
        return this;
    }

    private void writeHead(final Writer writer) {
        try {
            final Formatter formatter = getFormatter();
            if (formatter != null) {
                final String head = formatter.getHead(this);
                if (!head.isEmpty() && checkHeadEncoding) {
                    Charset cs = getCharset();
                    // UTF-8 is always safe since the UTF-16 chars in String(s) are always encodable
                    if (!StandardCharsets.UTF_8.equals(cs) && !cs.newEncoder().canEncode(head)) {
                        reportError("Section header cannot be encoded into charset \"" + cs.name() + "\"", null,
                                ErrorManager.GENERIC_FAILURE);
                        return;
                    }
                }
                writer.write(head);
            }
        } catch (Exception e) {
            reportError("Error writing section header", e, ErrorManager.WRITE_FAILURE);
        }
    }

    private void writeTail(final Writer writer) {
        try {
            final Formatter formatter = getFormatter();
            if (formatter != null) {
                final String tail = formatter.getTail(this);
                if (checkTailEncoding) {
                    if (!getCharset().newEncoder().canEncode(tail)) {
                        reportError("Section tail cannot be encoded into charset \"" + getCharset().name() + "\"", null,
                                ErrorManager.GENERIC_FAILURE);
                        return;
                    }
                }
                writer.write(tail);
            }
        } catch (Exception ex) {
            reportError("Error writing section tail", ex, ErrorManager.WRITE_FAILURE);
        }
    }

    /**
     * Flush this logger.
     */
    public void flush() {
        // todo - maybe this synch is not really needed... if there's a perf detriment, drop it
        lock.lock();
        try {
            safeFlush(writer);
            skippedFlushes = 0;
        } finally {
            lock.unlock();
        }
        super.flush();
    }

    /**
     * Close this logger.
     *
     * @throws SecurityException if the caller does not have sufficient permission
     */
    public void close() throws SecurityException {
        checkAccess();
        setWriter(null);
        super.close();
    }

    /**
     * Safely close the resource, reporting an error if the close fails.
     *
     * @param c the resource
     */
    protected void safeClose(Closeable c) {
        try {
            if (c != null)
                c.close();
        } catch (Exception e) {
            reportError("Error closing resource", e, ErrorManager.CLOSE_FAILURE);
        } catch (Throwable ignored) {
        }
    }

    void safeFlush(Flushable f) {
        try {
            if (f != null)
                f.flush();
        } catch (Exception e) {
            reportError("Error on flush", e, ErrorManager.FLUSH_FAILURE);
        } catch (Throwable ignored) {
        }
    }
}
