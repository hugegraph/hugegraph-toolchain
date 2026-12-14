/*
 *
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with this
 * work for additional information regarding copyright ownership. The ASF
 * licenses this file to You under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */

package org.apache.hugegraph.service.op;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.ElasticsearchTransport;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import lombok.extern.log4j.Log4j2;
import org.apache.commons.lang3.StringUtils;
import org.apache.http.HttpHost;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.hugegraph.config.HugeConfig;
import org.apache.hugegraph.options.HubbleOptions;
import org.apache.hugegraph.util.E;
import org.elasticsearch.client.RestClient;
import org.elasticsearch.client.RestClientBuilder;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

@Log4j2
public abstract class ESService {
    private static final String EXPORT_SCROLL_KEEP_ALIVE = "1m";
    private static final int EXPORT_BATCH_SIZE = 1000;

    @Autowired
    private HugeConfig config;

    // Ordered from the most severe to the least severe, LogService filters
    // by Arrays.copyOfRange(LEVELS, 0, index + 1), so the prefix of this
    // array must be exactly the levels at least as severe as the selected one
    public static final String[] LEVELS = new String[]{"OFF", "FATAL",
        "ERROR", "WARN", "INFO", "DEBUG", "TRACE"};

    public static volatile ElasticsearchClient elasticsearchClient;

    public synchronized ElasticsearchClient esClient() {

        if (elasticsearchClient != null) {
            return elasticsearchClient;
        }

        RestClient restClient = esRestClient();

        // Create the transport with a Jackson mapper
        ElasticsearchTransport transport = new RestClientTransport(
                restClient, new JacksonJsonpMapper());
        // And create the API client
        elasticsearchClient = new ElasticsearchClient(transport);

        return elasticsearchClient;
    }

    protected RestClient esRestClient() {
        String esURLS = null;

        // Get monitor.url from system.env
        esURLS = System.getenv(HubbleOptions.ES_URL.name());
        if (StringUtils.isEmpty(esURLS)) {
            // get monitor.url from file: hugegraph-hubble.properties
            esURLS = config.get(HubbleOptions.ES_URL);
        }

        E.checkArgument(StringUtils.isNotEmpty(esURLS),
                        "Please set \"es.urls\" in system environments " +
                                "or config file(hugegraph-hubble.properties).");

        String[] esAddresses = esURLS.split(",");
        HttpHost[] hosts = Arrays.stream(esAddresses)
                                 .map(HttpHost::create)
                                 .filter(Objects::nonNull)
                                 .toArray(HttpHost[]::new);
        log.debug("es.hosts:{}", Arrays.toString(hosts));

        RestClientBuilder restClientBuidler = RestClient.builder(hosts);

        String esUser = config.get(HubbleOptions.ES_USER);
        String esPassword = config.get(HubbleOptions.ES_PASSWORD);
        if (StringUtils.isNotEmpty(esUser)) {
            final CredentialsProvider credentialsProvider =
                    new BasicCredentialsProvider();
            credentialsProvider.setCredentials(AuthScope.ANY,
                                               new UsernamePasswordCredentials(
                                                       esUser,
                                                       esPassword));

            restClientBuidler.setHttpClientConfigCallback(
                    httpClientBuilder -> httpClientBuilder
                            .setDefaultCredentialsProvider(credentialsProvider)
            );
        }

        RestClient restClient = restClientBuidler.build();

        return restClient;
    }

    protected String logAuditPattern() {
        return config.get(HubbleOptions.LOG_AUDIT_PATTERN);
    }

    protected int exportCountLimit() {
        return config.get(HubbleOptions.LOG_EXPORT_COUNT);
    }

    protected int maxResultWindow() {
        return config.get(HubbleOptions.MAX_RESULT_WINDOW);
    }

    protected <T> List<T> exportHits(List<String> indexes, List<Query> filters, String timestampField,
                                     Function<Hit<Map>, T> toEntity) throws IOException {
        if (indexes.isEmpty()) {
            return List.of();
        }

        int limit = this.exportCountLimit();
        int batchSize = Math.min(limit, Math.min(this.maxResultWindow(), EXPORT_BATCH_SIZE));
        ElasticsearchClient client = this.esClient();
        // Scroll keeps one search snapshot, including tied timestamps across shards.
        SearchResponse<Map> page = client.search(request -> request.index(indexes)
                .size(batchSize).scroll(time -> time.time(EXPORT_SCROLL_KEEP_ALIVE))
                .allowPartialSearchResults(false).query(query -> query.bool(bool -> bool.must(filters)))
                .sort(sort -> sort.field(field -> field.field(timestampField).order(SortOrder.Asc)))
                .sort(sort -> sort.field(field -> field.field("_doc").order(SortOrder.Asc))), Map.class);
        String cursor = page.scrollId();
        List<T> records = new ArrayList<>();
        try {
            while (true) {
                if (page.timedOut() || page.shards().failed().intValue() > 0) {
                    throw new IOException("Elasticsearch returned an incomplete export page");
                }
                List<Hit<Map>> hits = page.hits().hits();
                int pageSize = Math.min(hits.size(), limit - records.size());
                for (int i = 0; i < pageSize; i++) {
                    records.add(toEntity.apply(hits.get(i)));
                }
                if (hits.isEmpty() || records.size() == limit) {
                    return records;
                }
                if (page.scrollId() == null) {
                    throw new IOException("Elasticsearch did not return an export cursor");
                }
                String currentCursor = page.scrollId();
                page = client.scroll(request -> request.scrollId(currentCursor)
                        .scroll(time -> time.time(EXPORT_SCROLL_KEEP_ALIVE)), Map.class);
                if (page.scrollId() != null) {
                    cursor = page.scrollId();
                }
            }
        } finally {
            if (cursor != null) {
                String lastCursor = cursor;
                try {
                    client.clearScroll(request -> request.scrollId(lastCursor));
                } catch (IOException | RuntimeException failure) {
                    log.warn("Failed to close Elasticsearch export cursor", failure);
                }
            }
        }
    }
}
