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

import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.apache.hugegraph.loader.exception.LoadException;
import org.apache.hugegraph.loader.source.file.FileFormat;
import org.apache.hugegraph.loader.source.kafka.KafkaSource;
import org.apache.hugegraph.testutil.Assert;
import org.apache.kafka.clients.consumer.CommitFailedException;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.consumer.OffsetResetStrategy;
import org.apache.kafka.common.TopicPartition;
import org.junit.Test;

public class KafkaReaderTest {

    private static final TopicPartition FIRST = new TopicPartition("input", 0);
    private static final TopicPartition SECOND = new TopicPartition("input", 1);

    @Test
    public void testLatestStartSurvivesRestartWithoutOverwritingEarlierCommits() {
        try (AssignmentConsumer first = new AssignmentConsumer();
             KafkaReader reader = new KafkaReader(source(false), first)) {
            first.updateEndOffsets(Map.of(FIRST, 5L, SECOND, 100L));
            first.commitSync(Map.of(SECOND, new OffsetAndMetadata(2)));
            first.assignAndNotify(Set.of(FIRST, SECOND));
            Assert.assertEquals(5L, first.position(FIRST));
            Assert.assertEquals(5L, first.committed(Set.of(FIRST)).get(FIRST).offset());
            Assert.assertEquals(2L, first.committed(Set.of(SECOND)).get(SECOND).offset());
            Assert.assertEquals(Set.of(FIRST), first.queriedEndOffsets);

            try (AssignmentConsumer restarted = new AssignmentConsumer();
                 KafkaReader replay = new KafkaReader(source(false), restarted)) {
                restarted.commitSync(first.committed(Set.of(FIRST, SECOND)));
                restarted.updateEndOffsets(Map.of(FIRST, 12L, SECOND, 150L));
                restarted.assignAndNotify(Set.of(FIRST, SECOND));
                Assert.assertEquals(5L, restarted.position(FIRST));
                Assert.assertEquals(2L, restarted.position(SECOND));
                Assert.assertTrue(restarted.queriedEndOffsets.isEmpty());
            }
        }
    }

    @Test
    public void testChangedAssignmentDoesNotAnchorAnOldPartition() {
        try (AssignmentConsumer consumer = new AssignmentConsumer();
             KafkaReader reader = new KafkaReader(source(false), consumer)) {
            consumer.updateEndOffsets(Map.of(FIRST, 5L));
            consumer.changeAssignmentOnEndLookup = true;
            Assert.assertThrows(LoadException.class, () -> consumer.assignAndNotify(Set.of(FIRST)));
            Assert.assertNull(consumer.committed(Set.of(FIRST)).get(FIRST));
            Assert.assertTrue(consumer.seeks.isEmpty());
        }
    }

    @Test
    public void testFailedAnchorDoesNotSeek() {
        try (AssignmentConsumer consumer = new AssignmentConsumer();
             KafkaReader reader = new KafkaReader(source(false), consumer)) {
            consumer.updateEndOffsets(Map.of(FIRST, 5L));
            consumer.failCommit = true;
            Assert.assertThrows(CommitFailedException.class, () -> consumer.assignAndNotify(Set.of(FIRST)));
            Assert.assertTrue(consumer.seeks.isEmpty());
        }
    }

    @Test
    public void testEarliestDoesNotAnchorLatestOffsets() {
        try (AssignmentConsumer consumer = new AssignmentConsumer();
             KafkaReader reader = new KafkaReader(source(true), consumer)) {
            consumer.assignAndNotify(Set.of(FIRST));
            Assert.assertNull(consumer.committed(Set.of(FIRST)).get(FIRST));
            Assert.assertTrue(consumer.queriedEndOffsets.isEmpty());
        }
    }

    private static KafkaSource source(boolean fromBeginning) {
        KafkaSource source = new KafkaSource();
        source.setTopic("input");
        source.setFormat(FileFormat.JSON);
        source.setFromBeginning(fromBeginning);
        return source;
    }

    private static class AssignmentConsumer extends MockConsumer<String, String> {

        private ConsumerRebalanceListener listener;
        private Set<TopicPartition> queriedEndOffsets = Set.of();
        private final Set<TopicPartition> seeks = new HashSet<>();
        private boolean changeAssignmentOnEndLookup;
        private boolean failCommit;

        AssignmentConsumer() {
            super(OffsetResetStrategy.NONE);
        }

        @Override
        public void subscribe(Collection<String> topics, ConsumerRebalanceListener listener) {
            super.subscribe(topics, listener);
            this.listener = listener;
        }

        void assignAndNotify(Set<TopicPartition> partitions) {
            // Kafka 3.2 MockConsumer applies the assignment but does not invoke the callback.
            this.rebalance(partitions);
            this.listener.onPartitionsAssigned(partitions);
        }

        @Override
        public Map<TopicPartition, Long> endOffsets(Collection<TopicPartition> partitions, Duration timeout) {
            this.queriedEndOffsets = Set.copyOf(partitions);
            Map<TopicPartition, Long> offsets = super.endOffsets(partitions, timeout);
            if (this.changeAssignmentOnEndLookup) {
                this.rebalance(Set.of(SECOND));
            }
            return offsets;
        }

        @Override
        public void commitSync(Map<TopicPartition, OffsetAndMetadata> offsets, Duration timeout) {
            if (this.failCommit) {
                throw new CommitFailedException();
            }
            super.commitSync(offsets, timeout);
        }

        @Override
        public void seek(TopicPartition partition, long offset) {
            super.seek(partition, offset);
            this.seeks.add(partition);
        }
    }
}
