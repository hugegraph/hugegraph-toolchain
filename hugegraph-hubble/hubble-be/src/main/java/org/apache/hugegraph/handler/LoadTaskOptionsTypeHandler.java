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

package org.apache.hugegraph.handler;

import java.lang.reflect.Field;

import org.apache.hugegraph.loader.executor.LoadOptions;

import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;

public class LoadTaskOptionsTypeHandler extends JacksonTypeHandler {

    public LoadTaskOptionsTypeHandler(Class<?> type) {
        super(type);
    }

    public LoadTaskOptionsTypeHandler(Class<?> type, Field field) {
        super(type, field);
    }

    @Override
    public Object parse(String json) {
        try {
            return getObjectMapper().readerFor(LoadOptions.class)
                                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                                    .readValue(json);
        } catch (JsonProcessingException failure) {
            // The stock handler logs the raw JSON, which can contain old credentials.
            throw new IllegalArgumentException("Could not read load task options: " +
                                               failure.getClass().getSimpleName());
        }
    }
}
