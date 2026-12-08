/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.hugegraph.loader.reader.kafka;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.hugegraph.loader.exception.LoadException;
import org.apache.hugegraph.loader.source.file.FileFormat;
import org.apache.hugegraph.loader.source.kafka.KafkaSource;
import org.apache.hugegraph.testutil.Assert;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.consumer.OffsetResetStrategy;
import org.apache.kafka.common.TopicPartition;
import org.junit.Test;

public class KafkaWindowAcknowledgementTest {

    private static final TopicPartition FIRST = new TopicPartition("input", 0);
    private static final TopicPartition SECOND = new TopicPartition("input", 1);

    @Test(timeout = 5000)
    public void testCommitsEachPartitionOnlyAfterAllWritesSucceed() {
        AssignmentConsumer consumer = new AssignmentConsumer();
        try (KafkaReader reader = new KafkaReader(source(), consumer)) {
            consumer.assignAndNotify(Set.of(FIRST, SECOND));
            addRecord(consumer, FIRST, 7L);
            addRecord(consumer, SECOND, 13L);
            KafkaReader.Window window = reader.readWindow(2);
            Assert.assertEquals(2, window.lines().size());

            CompletableFuture<Boolean> firstWrite = new CompletableFuture<>();
            CompletableFuture<Boolean> secondWrite = new CompletableFuture<>();
            consumer.schedulePollTask(() -> {
                Assert.assertEquals(Set.of(FIRST, SECOND), consumer.paused());
                Assert.assertEquals(7L, consumer.committed(Set.of(FIRST)).get(FIRST).offset());
                Assert.assertEquals(13L, consumer.committed(Set.of(SECOND)).get(SECOND).offset());
                firstWrite.complete(true);
            });
            consumer.schedulePollTask(() -> {
                Assert.assertEquals(7L, consumer.committed(Set.of(FIRST)).get(FIRST).offset());
                Assert.assertEquals(13L, consumer.committed(Set.of(SECOND)).get(SECOND).offset());
                secondWrite.complete(true);
            });

            reader.confirm(window, List.of(firstWrite, secondWrite), () -> false);

            Assert.assertEquals(8L, consumer.committed(Set.of(FIRST)).get(FIRST).offset());
            Assert.assertEquals(14L, consumer.committed(Set.of(SECOND)).get(SECOND).offset());
            Assert.assertTrue(consumer.paused().isEmpty());
        }
    }

    @Test
    public void testKeepsPreviousCommitWhenWriteReturnsFalse() {
        assertWriteRejected(CompletableFuture.completedFuture(false));
    }

    @Test
    public void testKeepsPreviousCommitWhenWriteIsCancelled() {
        CompletableFuture<Boolean> write = new CompletableFuture<>();
        write.cancel(false);
        assertWriteRejected(write);
    }

    @Test(timeout = 5000)
    public void testKeepsPreviousCommitAfterPartitionIsRevokedAndReassigned() {
        AssignmentConsumer consumer = new AssignmentConsumer();
        try (KafkaReader reader = new KafkaReader(source(), consumer)) {
            KafkaReader.Window window = readOneRecord(reader, consumer);
            CompletableFuture<Boolean> write = new CompletableFuture<>();
            consumer.schedulePollTask(() -> {
                consumer.assignAndNotify(Set.of(FIRST));
                write.complete(true);
            });

            Assert.assertThrows(LoadException.class,
                                () -> reader.confirm(window, List.of(write), () -> false));

            Assert.assertTrue(write.isDone());
            Assert.assertEquals(7L, consumer.committed(Set.of(FIRST)).get(FIRST).offset());
        }
    }

    @Test
    public void testKeepsPreviousCommitWhenStoppedAfterWritesSucceed() {
        AssignmentConsumer consumer = new AssignmentConsumer();
        try (KafkaReader reader = new KafkaReader(source(), consumer)) {
            KafkaReader.Window window = readOneRecord(reader, consumer);
            AtomicBoolean stopped = new AtomicBoolean();
            consumer.schedulePollTask(() -> stopped.set(true));

            Assert.assertThrows(LoadException.class,
                                () -> reader.confirm(window, List.of(CompletableFuture.completedFuture(true)),
                                                     stopped::get));

            Assert.assertTrue(stopped.get());
            Assert.assertEquals(7L, consumer.committed(Set.of(FIRST)).get(FIRST).offset());
        }
    }

    @Test
    public void testReportsTombstonePositionWithoutCommittingWindow() {
        AssignmentConsumer consumer = new AssignmentConsumer();
        try (KafkaReader reader = new KafkaReader(source(), consumer)) {
            consumer.assignAndNotify(Set.of(FIRST));
            addRecord(consumer, FIRST, 7L);
            consumer.addRecord(new ConsumerRecord<>(FIRST.topic(), FIRST.partition(), 8L, "record-key", null));

            Throwable failure = Assert.assertThrows(LoadException.class, () -> reader.readWindow(2));

            Assert.assertTrue(failure.getMessage().contains("topic 'input', partition 0, offset 8"));
            Assert.assertFalse(failure.getMessage().contains("record-key"));
            Assert.assertEquals(7L, consumer.committed(Set.of(FIRST)).get(FIRST).offset());
        }
    }

    @Test
    public void testCommitsOnlyRecordsDeliveredWithinReadLimit() {
        AssignmentConsumer consumer = new AssignmentConsumer();
        try (KafkaReader reader = new KafkaReader(source(), consumer)) {
            consumer.assignAndNotify(Set.of(FIRST));
            addRecord(consumer, FIRST, 7L);
            addRecord(consumer, FIRST, 8L);
            addRecord(consumer, FIRST, 9L);
            KafkaReader.Window window = reader.readWindow(2);
            Assert.assertEquals(2, window.lines().size());
            Assert.assertEquals(10L, consumer.position(FIRST));

            List<CompletableFuture<Boolean>> writes = List.of(CompletableFuture.completedFuture(true),
                                                             CompletableFuture.completedFuture(true));
            reader.confirm(window, writes, () -> false);

            Assert.assertEquals(9L, consumer.committed(Set.of(FIRST)).get(FIRST).offset());
        }
    }

    private static void assertWriteRejected(CompletableFuture<Boolean> write) {
        AssignmentConsumer consumer = new AssignmentConsumer();
        try (KafkaReader reader = new KafkaReader(source(), consumer)) {
            KafkaReader.Window window = readOneRecord(reader, consumer);

            Assert.assertThrows(LoadException.class,
                                () -> reader.confirm(window, List.of(write), () -> false));

            Assert.assertEquals(7L, consumer.committed(Set.of(FIRST)).get(FIRST).offset());
            Assert.assertTrue(consumer.paused().isEmpty());
        }
    }

    private static KafkaReader.Window readOneRecord(KafkaReader reader, AssignmentConsumer consumer) {
        consumer.assignAndNotify(Set.of(FIRST));
        consumer.commitSync(Map.of(FIRST, new OffsetAndMetadata(7L)));
        addRecord(consumer, FIRST, 7L);
        KafkaReader.Window window = reader.readWindow(1);
        Assert.assertEquals(1, window.lines().size());
        return window;
    }

    private static void addRecord(MockConsumer<String, String> consumer, TopicPartition partition, long offset) {
        consumer.addRecord(new ConsumerRecord<>(partition.topic(), partition.partition(),
                                                offset, null, "{\"id\":1}"));
    }

    private static KafkaSource source() {
        KafkaSource source = new KafkaSource();
        source.setTopic("input");
        source.setFormat(FileFormat.JSON);
        source.setFromBeginning(true);
        return source;
    }

    private static final class AssignmentConsumer extends MockConsumer<String, String> {

        private ConsumerRebalanceListener listener;

        AssignmentConsumer() {
            super(OffsetResetStrategy.EARLIEST);
            this.updateBeginningOffsets(Map.of(FIRST, 7L, SECOND, 13L));
        }

        @Override
        public void subscribe(Collection<String> topics, ConsumerRebalanceListener listener) {
            super.subscribe(topics, listener);
            this.listener = listener;
        }

        void assignAndNotify(Set<TopicPartition> partitions) {
            // Kafka 3.2 MockConsumer updates assignment without invoking the callbacks.
            Set<TopicPartition> previous = this.assignment();
            if (!previous.isEmpty()) {
                this.listener.onPartitionsRevoked(previous);
            }
            this.rebalance(partitions);
            this.listener.onPartitionsAssigned(partitions);
        }
    }
}
