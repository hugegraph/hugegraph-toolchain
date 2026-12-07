/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with this
 * work for additional information regarding copyright ownership. The ASF
 * licenses this file to You under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance with the
 * License. You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.hugegraph.loader.progress;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.apache.hugegraph.loader.mapping.InputStruct;

public final class AcknowledgedFileProgress {

    private static final int MAX_PENDING = 16;

    private final InputStruct struct;
    private final Deque<Pending> pending = new ArrayDeque<>();
    private Entry acknowledged;
    private boolean gap;

    public AcknowledgedFileProgress(InputStruct struct) {
        this.struct = struct;
    }

    /** Records the cursor of one flush from the reader, in reading order. */
    public void track(FileItemProgress cursor, boolean eof, List<CompletableFuture<Boolean>> receipts) {
        Entry entry = new Entry(this.struct, cursor.withOffset(cursor.offset()), eof);
        List<CompletableFuture<Boolean>> writes = List.copyOf(receipts);
        CompletableFuture<Boolean> confirmed = CompletableFuture.allOf(writes.toArray(CompletableFuture<?>[]::new))
                .handle((ignored, error) -> error == null &&
                        writes.stream().allMatch(write -> Boolean.TRUE.equals(write.getNow(false))));
        // Only the reader can wait for space. The shutdown thread can always take a snapshot.
        while (true) {
            CompletableFuture<Boolean> oldest;
            synchronized (this) {
                this.advance();
                if (this.gap) {
                    return;
                }
                if (this.pending.size() < MAX_PENDING) {
                    this.pending.addLast(new Pending(entry, confirmed));
                    return;
                }
                oldest = this.pending.getFirst().confirmed();
            }
            oldest.join();
        }
    }

    /** Stops tracking at an unproven flush without dropping earlier pending receipts. */
    public synchronized void markUnconfirmed() {
        this.gap = true;
    }

    public synchronized Entry snapshot() {
        this.advance();
        if (this.acknowledged == null) {
            return null;
        }
        FileItemProgress cursor = this.acknowledged.cursor();
        return new Entry(this.struct, cursor.withOffset(cursor.offset()), this.acknowledged.eof());
    }

    private void advance() {
        while (!this.pending.isEmpty() && this.pending.getFirst().confirmed().isDone()) {
            Pending next = this.pending.removeFirst();
            if (!next.confirmed().getNow(false)) {
                this.gap = true;
                this.pending.clear();
                return;
            }
            this.acknowledged = next.entry();
        }
    }

    public record Entry(InputStruct struct, FileItemProgress cursor, boolean eof) {
    }

    private record Pending(Entry entry, CompletableFuture<Boolean> confirmed) {
    }
}
