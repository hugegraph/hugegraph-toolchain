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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import org.apache.hugegraph.loader.constant.Constants;
import org.apache.hugegraph.loader.exception.InitException;
import org.apache.hugegraph.loader.exception.LoadException;
import org.apache.hugegraph.loader.executor.LoadContext;
import org.apache.hugegraph.loader.mapping.InputStruct;
import org.apache.hugegraph.loader.parser.CsvLineParser;
import org.apache.hugegraph.loader.parser.JsonLineParser;
import org.apache.hugegraph.loader.parser.LineParser;
import org.apache.hugegraph.loader.parser.TextLineParser;
import org.apache.hugegraph.loader.reader.AbstractReader;
import org.apache.hugegraph.loader.reader.line.Line;
import org.apache.hugegraph.loader.source.file.FileFormat;
import org.apache.hugegraph.loader.source.kafka.KafkaSource;
import org.apache.hugegraph.util.Log;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;

import com.google.common.collect.ImmutableList;

import lombok.SneakyThrows;

public class KafkaReader extends AbstractReader {

    private static final Logger LOG = Log.logger(KafkaReader.class);

    private final KafkaSource source;

    private final LineParser parser;
    private Queue<String> batch;

    private static final String BASE_CONSUMER_GROUP = "kafka-reader-base";
    private static final Duration OFFSET_TIMEOUT = Duration.ofSeconds(5);

    private final Consumer<String, String> dataConsumer;
    private final boolean earlyStop;
    private boolean emptyPoll;
    private long assignmentVersion;

    public KafkaReader(KafkaSource source) {
        this(source, new KafkaConsumer<>(consumerProperties(source)));
    }

    KafkaReader(KafkaSource source, Consumer<String, String> dataConsumer) {
        this.source = source;
        this.dataConsumer = dataConsumer;
        this.parser = createLineParser();
        this.earlyStop = source.isEarlyStop();
        this.dataConsumer.subscribe(ImmutableList.of(source.getTopic()), new ConsumerRebalanceListener() {
            @Override
            public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
                KafkaReader.this.assignmentVersion++;
            }

            @Override
            public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
                KafkaReader.this.assignmentVersion++;
                if (!partitions.isEmpty()) {
                    KafkaReader.this.anchorStartOffsets(partitions);
                }
            }
        });
    }

    @Override
    public void init(LoadContext context,
                     InputStruct struct) throws InitException {
        this.progress(context, struct);
    }

    @Override
    public void confirmOffset() {
        // Do Nothing
    }

    /**
     * Reads a bounded Kafka poll window. Only delivered records within the caller's read limit
     * are eligible for acknowledgement.
     */
    public Window readWindow(long limit) {
        return this.readWindow(this.pollWindow(), limit);
    }

    public PolledWindow pollWindow() {
        ConsumerRecords<String, String> records =
                this.dataConsumer.poll(Duration.ofMillis(Constants.KAFKA_POLL_DURATION));
        this.emptyPoll = records.isEmpty() && this.dataConsumer.groupMetadata().generationId() >= 0;
        return new PolledWindow(records, this.assignmentVersion);
    }

    public Window readWindow(PolledWindow polled, long limit) {
        List<Line> lines = new ArrayList<>();
        Map<TopicPartition, OffsetAndMetadata> offsets = new HashMap<>();
        for (ConsumerRecord<String, String> record : polled.records()) {
            if (lines.size() >= limit) {
                break;
            }
            if (record.value() == null) {
                throw new LoadException("Unsupported Kafka tombstone at topic '%s', partition %s, offset %s. " +
                                        "This window was not committed",
                                        record.topic(), record.partition(), record.offset());
            }
            Line line = this.parser.parse(this.source.header(), record.value());
            if (line == null) {
                throw new LoadException("Kafka records without a parsed line cannot be confirmed");
            }
            lines.add(line);
            offsets.put(new TopicPartition(record.topic(), record.partition()),
                        new OffsetAndMetadata(record.offset() + 1L));
        }
        return new Window(List.copyOf(lines), Map.copyOf(offsets), polled.assignmentVersion());
    }

    public void confirm(Window window, List<CompletableFuture<Boolean>> writes, BooleanSupplier stopped) {
        Set<TopicPartition> assigned = this.dataConsumer.assignment();
        checkWindow(window, stopped);
        this.dataConsumer.pause(assigned);
        try {
            CompletableFuture<?> completion = CompletableFuture.allOf(writes.toArray(new CompletableFuture<?>[0]));
            // The write tasks own their request timeout and retry policy.
            while (!completion.isDone()) {
                this.dataConsumer.poll(Duration.ofMillis(100));
                checkWindow(window, stopped);
            }
            if (completion.isCompletedExceptionally() ||
                writes.stream().anyMatch(write -> !Boolean.TRUE.equals(write.join()))) {
                throw new LoadException("Kafka window did not receive successful write acknowledgements");
            }
            this.dataConsumer.poll(Duration.ZERO);
            checkWindow(window, stopped);
            this.dataConsumer.commitSync(window.offsets(), OFFSET_TIMEOUT);
        } finally {
            if (window.assignmentVersion() == this.assignmentVersion) {
                this.dataConsumer.resume(assigned);
            }
        }
    }

    private void checkWindow(Window window, BooleanSupplier stopped) {
        if (stopped.getAsBoolean() || Thread.currentThread().isInterrupted() ||
            window.assignmentVersion() != this.assignmentVersion ||
            !this.dataConsumer.assignment().containsAll(window.offsets().keySet())) {
            throw new LoadException("Kafka window stopped or lost its partition assignment before confirmation");
        }
    }

    public record PolledWindow(ConsumerRecords<String, String> records, long assignmentVersion) {
    }

    public record Window(List<Line> lines, Map<TopicPartition, OffsetAndMetadata> offsets,
                         long assignmentVersion) {
    }

    @Override
    public void close() {
        this.dataConsumer.close();
    }

    @Override
    public boolean multiReaders() {
        return false;
    }

    @Override
    public boolean hasNext() {
        return !this.earlyStop || !this.emptyPoll;
    }

    @Override
    public Line next() {
        if (batch == null || batch.size() == 0) {
            batch = nextBatch();
        }

        String rawValue = batch.poll();
        if (rawValue != null) {
            return this.parser.parse(this.source.header(), rawValue);
        } else {
            this.emptyPoll = true;
        }

        return null;
    }

    private int getKafkaTopicPartitionCount() {
        Properties props = new Properties();
        props.put("bootstrap.servers", this.source.getBootstrapServer());
        props.put("group.id", BASE_CONSUMER_GROUP);

        KafkaConsumer<?, ?> consumer = new KafkaConsumer<>(props);
        int count = consumer.partitionsFor(this.source.getTopic()).size();
        consumer.close();

        return count;
    }

    static Properties consumerProperties(KafkaSource source) {
        Properties props = new Properties();
        props.put("bootstrap.servers", source.getBootstrapServer());
        props.put("max.poll.records", source.getBatchSize());
        props.put("group.id", source.getGroup());
        props.put("enable.auto.commit", "false");
        props.put("session.timeout.ms", String.valueOf(Constants.KAFKA_SESSION_TIMEOUT));
        // Assignment anchors new starts. An expired committed offset must fail.
        props.put("auto.offset.reset", "none");
        props.put("key.deserializer", StringDeserializer.class.getName());
        props.put("value.deserializer", StringDeserializer.class.getName());
        return props;
    }

    private void anchorStartOffsets(Collection<TopicPartition> partitions) {
        Set<TopicPartition> assigned = Set.copyOf(this.dataConsumer.assignment());
        long version = this.assignmentVersion;
        int generation = this.dataConsumer.groupMetadata().generationId();
        Set<TopicPartition> missing = new HashSet<>(partitions);
        Map<TopicPartition, OffsetAndMetadata> committed = this.dataConsumer.committed(missing, OFFSET_TIMEOUT);
        missing.removeIf(partition -> committed.get(partition) != null);
        if (missing.isEmpty()) {
            return;
        }

        Map<TopicPartition, Long> offsets = this.source.isFromBeginning() ?
                                            this.dataConsumer.beginningOffsets(missing, OFFSET_TIMEOUT) :
                                            this.dataConsumer.endOffsets(missing, OFFSET_TIMEOUT);
        Map<TopicPartition, OffsetAndMetadata> starts = new HashMap<>();
        for (TopicPartition partition : missing) {
            Long offset = offsets.get(partition);
            if (offset == null || offset < 0L) {
                throw new LoadException("Kafka did not return a valid start offset");
            }
            starts.put(partition, new OffsetAndMetadata(offset));
        }
        this.checkStartAssignment(assigned, missing, version, generation);
        // Persist the initial reset position before reading any new records. Restart can then
        // recover records fetched but not yet acknowledged by Loader.
        this.dataConsumer.commitSync(starts, OFFSET_TIMEOUT);
        this.checkStartAssignment(assigned, missing, version, generation);
        starts.forEach((partition, offset) -> this.dataConsumer.seek(partition, offset.offset()));
    }

    private void checkStartAssignment(Set<TopicPartition> assigned, Set<TopicPartition> missing,
                                      long version, int generation) {
        if (Thread.currentThread().isInterrupted() || version != this.assignmentVersion ||
            generation != this.dataConsumer.groupMetadata().generationId() ||
            !assigned.equals(this.dataConsumer.assignment()) || !assigned.containsAll(missing)) {
            throw new LoadException("Kafka assignment changed before anchoring start offsets");
        }
    }

    @SneakyThrows
    private Deque<String> nextBatch() {
        ConsumerRecords<String, String> records =
                dataConsumer.poll(Duration.ofMillis(Constants.KAFKA_POLL_DURATION));
        Deque<String> queue = new ArrayDeque<>(records.count());
        if (records.count() == 0) {
            Thread.sleep(Constants.KAFKA_POLL_GAP_INTERVAL);
        } else {
            for (ConsumerRecord<String, String> record : records) {
                queue.add(record.value());
            }
        }

        return queue;
    }

    private LineParser createLineParser() {
        FileFormat format = source.getFormat();
        switch (format) {
            case CSV:
                return new CsvLineParser();
            case TEXT:
                return new TextLineParser(source.getDelimiter());
            case JSON:
                return new JsonLineParser();
            default:
                throw new AssertionError(String.format(
                        "Unsupported file format '%s' of source '%s'",
                        format, source));
        }
    }
}
