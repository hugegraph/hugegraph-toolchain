/*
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

package org.apache.hugegraph.controller.op;

import java.io.IOException;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.TimeZone;

import org.apache.hugegraph.common.Constant;
import org.apache.hugegraph.entity.op.LogEntity;
import org.apache.hugegraph.handler.ExceptionAdvisor;
import org.apache.hugegraph.handler.MessageSourceHandler;
import org.apache.hugegraph.handler.ResponseAdvisor;
import org.apache.hugegraph.service.op.LogService;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

public class LogControllerTest {

    @Test
    public void testExportFilenameUsesBusinessTimezoneWhenJvmUsesUtc() throws Exception {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
            LogController controller = new LogController();
            controller.logService = Mockito.mock(LogService.class);
            LogService.LogReq request = new LogService.LogReq();
            request.startDatetime = Date.from(Instant.parse("2026-07-12T16:00:00Z"));
            request.endDatetime = Date.from(Instant.parse("2026-07-12T17:02:03Z"));
            Mockito.when(controller.logService.export(request)).thenReturn(List.of());
            MockHttpServletResponse response = new MockHttpServletResponse();

            controller.export(response, request);

            Assert.assertEquals("attachment;filename=log_20260713000000_20260713010203.txt",
                                response.getHeader("Content-Disposition"));
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @Test
    public void testExportFilenameRetainsOpenEndedRange() throws Exception {
        LogController controller = new LogController();
        controller.logService = Mockito.mock(LogService.class);
        LogService.LogReq request = new LogService.LogReq();
        Mockito.when(controller.logService.export(request)).thenReturn(List.of());
        MockHttpServletResponse response = new MockHttpServletResponse();

        controller.export(response, request);

        Assert.assertEquals("attachment;filename=log_begin_end.txt", response.getHeader("Content-Disposition"));
    }

    @Test
    public void testExportSearchFailureReturnsAnErrorWithoutAttachmentHeaders() throws Exception {
        LogController controller = new LogController();
        controller.logService = Mockito.mock(LogService.class);
        Mockito.when(controller.logService.export(Mockito.any(LogService.LogReq.class)))
               .thenThrow(new IOException("Elasticsearch returned an incomplete export page"));
        ExceptionAdvisor exceptions = new ExceptionAdvisor();
        MessageSourceHandler messages = Mockito.mock(MessageSourceHandler.class);
        Mockito.when(messages.getMessage(Mockito.anyString(), Mockito.isNull(Object[].class)))
               .thenAnswer(call -> call.getArgument(0));
        ReflectionTestUtils.setField(exceptions, "messageSourceHandler", messages);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                                     .setControllerAdvice(exceptions, new ResponseAdvisor()).build();

        mvc.perform(post(Constant.API_VERSION + "logs/export")
                   .contentType(MediaType.APPLICATION_JSON).content("{}"))
           .andExpect(status().isInternalServerError())
           .andExpect(header().doesNotExist("Content-Disposition"))
           .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
           .andExpect(jsonPath("$.status").value(500));
    }

    @Test
    public void testExportSuccessReturnsUtf8Attachment() throws Exception {
        LogController controller = new LogController();
        controller.logService = Mockito.mock(LogService.class);
        Mockito.when(controller.logService.export(Mockito.any(LogService.LogReq.class)))
               .thenReturn(List.of(LogEntity.builder().message("日志内容").build()));

        MockMvcBuilders.standaloneSetup(controller).build()
                       .perform(post(Constant.API_VERSION + "logs/export")
                               .contentType(MediaType.APPLICATION_JSON).content("{}"))
                       .andExpect(status().isOk())
                       .andExpect(header().string("Content-Disposition", "attachment;filename=log_begin_end.txt"))
                       .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_OCTET_STREAM))
                       .andExpect(content().string("日志内容\n"));
    }
}
