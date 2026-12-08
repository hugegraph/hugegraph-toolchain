/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.hugegraph.service.auth;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import org.apache.hugegraph.common.Constant;
import org.apache.hugegraph.config.HugeConfig;
import org.apache.hugegraph.controller.auth.GraphSpaceUserController;
import org.apache.hugegraph.controller.auth.UserController;
import org.apache.hugegraph.driver.AuthManager;
import org.apache.hugegraph.driver.GraphSpaceManager;
import org.apache.hugegraph.driver.HugeClient;
import org.apache.hugegraph.entity.auth.BelongEntity;
import org.apache.hugegraph.entity.auth.RoleEntity;
import org.apache.hugegraph.entity.auth.UserEntity;
import org.apache.hugegraph.entity.auth.UserView;
import org.apache.hugegraph.exception.ExternalException;
import org.apache.hugegraph.exception.ParameterizedException;
import org.apache.hugegraph.handler.ExceptionAdvisor;
import org.apache.hugegraph.handler.MessageSourceHandler;
import org.apache.hugegraph.handler.ResponseAdvisor;
import org.apache.hugegraph.options.HubbleOptions;
import org.apache.hugegraph.structure.auth.Belong;
import org.apache.hugegraph.structure.auth.Group;
import org.apache.hugegraph.structure.auth.HugePermission;
import org.apache.hugegraph.structure.auth.User;
import org.apache.hugegraph.testutil.Assert;
import org.apache.hugegraph.util.JsonUtil;

public class GraphSpaceUserServiceTest {

    private HugeClient client;
    private AuthManager auth;
    private GraphSpaceManager graphSpace;
    private BelongService belongService;
    private GraphSpaceUserService service;

    @Before
    public void setup() {
        this.client = Mockito.mock(HugeClient.class);
        this.auth = Mockito.mock(AuthManager.class);
        this.graphSpace = Mockito.mock(GraphSpaceManager.class);
        this.belongService = Mockito.mock(BelongService.class);
        this.service = new GraphSpaceUserService();
        ReflectionTestUtils.setField(this.service, "belongService",
                                     this.belongService);
        Mockito.when(this.client.auth()).thenReturn(this.auth);
        Mockito.when(this.client.auth(Mockito.anyString())).thenReturn(this.auth);
        Mockito.when(this.client.graphSpace()).thenReturn(this.graphSpace);
        Mockito.when(this.client.supportsDefaultRole()).thenReturn(true);
        Mockito.when(this.auth.listSuperAdmin())
               .thenReturn(Collections.emptyList());
    }

    @Test
    public void testPermissionPresetFailureHasActionableErrorKey() {
        Mockito.when(this.client.supportsDefaultRole()).thenReturn(false);

        ParameterizedException error = null;
        try {
            this.service.validatePermissionPresets(
                    this.client, Collections.emptyList(), "GS_READ_ONLY");
        } catch (ParameterizedException e) {
            error = e;
        }

        Assert.assertNotNull(error);
        Assert.assertEquals("auth.permission-preset.unsupported",
                            error.getMessage());
    }

    @Test
    public void testGetUserResolvesUniqueAccountIdToRealId() {
        User account = new User();
        account.setId("user-42");
        account.name("alice@example.com");
        Mockito.when(this.client.findUserByName("alice@example.com"))
               .thenReturn(account);
        Mockito.when(this.belongService.list(
                         this.client, "team", null, "user-42"))
               .thenReturn(Collections.emptyList());

        UserView result = this.service.getUserByAccountId(
                this.client, "team", "alice@example.com");

        Assert.assertEquals("user-42", result.getId());
        Assert.assertEquals("alice@example.com", result.getName());
    }

    @Test
    public void testGetUserDoesNotHideConnectionFailure() {
        RuntimeException failure = new RuntimeException("connection timeout");
        Mockito.when(this.client.findUserByName("alice")).thenThrow(failure);

        Throwable actual = Assert.assertThrows(
                RuntimeException.class,
                () -> this.service.getUserByAccountId(
                        this.client, "team", "alice"));

        Assert.assertSame(failure, actual);
        Mockito.verify(this.auth, Mockito.never())
               .getUser(Mockito.anyString());
    }

    @Test
    public void testGraphSpacePresetRequiresAtLeastOneGraphSpace() {
        for (String preset : Arrays.asList(
                "GS_READ_ONLY", "GS_READ_WRITE", "GS_ADMIN")) {
            ParameterizedException error = null;
            try {
                this.service.validatePermissionPresets(
                        this.client, Collections.emptyList(), preset);
            } catch (ParameterizedException e) {
                error = e;
            }

            Assert.assertNotNull(error);
            Assert.assertEquals(
                    "auth.permission-preset.graphspace-required",
                    error.getMessage());
        }
        Mockito.verifyNoInteractions(this.graphSpace);
    }

    @Test
    public void testUnknownAccountPresetIsRejectedBeforeAccountCreation() {
        ParameterizedException error = null;
        try {
            this.service.validatePermissionPresets(
                    this.client, Collections.emptyList(), "UNKNOWN");
        } catch (ParameterizedException e) {
            error = e;
        }

        Assert.assertNotNull(error);
        Assert.assertEquals("auth.permission-preset.invalid",
                            error.getMessage());
        Mockito.verifyNoInteractions(this.graphSpace);
    }

    @Test
    public void testMixedGraphSpacePresetsAreRejected() {
        Mockito.when(this.graphSpace.listGraphSpace())
               .thenReturn(Collections.singletonList("team"));
        Map<String, String> permission = new HashMap<>();
        permission.put("graphspace", "team");
        permission.put("permission_preset", "GS_READ_ONLY");

        ParameterizedException error = null;
        try {
            this.service.validatePermissionPresets(
                    this.client, Collections.singletonList(permission),
                    "GS_READ_WRITE");
        } catch (ParameterizedException e) {
            error = e;
        }

        Assert.assertNotNull(error);
        Assert.assertEquals("auth.permission-preset.mismatch",
                            error.getMessage());
    }

    @Test
    public void testNullGraphSpacePermissionEntryIsRejected() {
        ParameterizedException error = null;
        try {
            this.service.validatePermissionPresets(
                    this.client, Collections.singletonList(null),
                    "GS_READ_ONLY");
        } catch (ParameterizedException e) {
            error = e;
        }

        Assert.assertNotNull(error);
        Assert.assertEquals("auth.permission-preset.entry-invalid",
                            error.getMessage());
    }

    @Test
    public void testListUsersMarksOnlyServerDefaultRolesAsPresets() {
        User user = user("u-1", "alice");
        Mockito.when(this.belongService.list(
                             this.client, "team", null, null))
               .thenReturn(Collections.emptyList());
        Mockito.when(this.auth.listSpaceMember("team"))
               .thenReturn(Collections.singletonList("alice"));
        Mockito.when(this.client.findUserByName("alice")).thenReturn(user);
        Mockito.when(this.graphSpace.checkDefaultRole(
                             "team", "alice", "observer"))
               .thenReturn(true);

        UserView view = this.service.listUsers(this.client, "team").get(0);

        Assert.assertEquals(1, view.getRoles().size());
        Assert.assertEquals("observer", view.getRoles().get(0).getName());
        Assert.assertEquals("GS_READ_ONLY",
                            view.getRoles().get(0).getPermissionPreset());
    }

    @Test
    public void testLegacyAccessUsesMembershipWithoutDefaultRoleApi() {
        Mockito.when(this.client.supportsDefaultRole()).thenReturn(false);
        Mockito.when(this.auth.listSpaceMember("team"))
               .thenReturn(Collections.singletonList("alice"));

        Assert.assertTrue(this.service.hasGraphSpaceAccess(
                          this.client, "team", "alice"));
        Assert.assertFalse(this.service.hasGraphSpaceAccess(
                           this.client, "team", "bob"));
        Mockito.verifyNoInteractions(this.graphSpace);
        Mockito.verify(this.auth, Mockito.times(2)).listSpaceMember("team");
    }

    @Test
    public void testModernCustomRoleAccessFallsBackToMembership() {
        Mockito.when(this.client.supportsDefaultRole()).thenReturn(true);
        Mockito.when(this.auth.listSpaceMember("team"))
               .thenReturn(Collections.singletonList("alice"));

        Assert.assertTrue(this.service.hasGraphSpaceAccess(
                          this.client, "team", "alice"));
        Assert.assertFalse(this.service.hasGraphSpaceAccess(
                           this.client, "team", "bob"));
    }

    @Test
    public void testModernRolePayloadRequiresPresetApi() {
        UserView user = new UserView(
                "u-1", "alice",
                Collections.singletonList(new RoleEntity("custom", "custom")));

        ParameterizedException error = null;
        try {
            this.service.createOrUpdate(this.client, "team", user);
        } catch (ParameterizedException e) {
            error = e;
        }

        Assert.assertNotNull(error);
        Assert.assertEquals("auth.permission-preset.required",
                            error.getMessage());
        Mockito.verifyNoInteractions(this.belongService);
        Mockito.verifyNoInteractions(this.auth);
    }

    @Test
    public void testGetUserMergesCustomAndExplicitDefaultRoles() {
        User user = user("u-1", "alice");
        BelongEntity custom = BelongEntity.builder()
                                          .userId("u-1")
                                          .userName("alice")
                                          .roleId("custom-id")
                                          .roleName("analyst")
                                          .build();
        Mockito.when(this.belongService.list(
                             this.client, "team", null, "u-1"))
               .thenReturn(Collections.singletonList(custom));
        Mockito.when(this.auth.getUser("u-1")).thenReturn(user);
        Mockito.when(this.graphSpace.checkDefaultRole(
                             "team", "alice", "observer"))
               .thenReturn(true);

        UserView view = this.service.getUser(this.client, "team", "u-1");

        Assert.assertEquals(2, view.getRoles().size());
        RoleEntity customRole = view.getRoles().get(0);
        RoleEntity defaultRole = view.getRoles().get(1);
        Assert.assertNull(customRole.getPermissionPreset());
        Assert.assertEquals("GS_READ_ONLY",
                            defaultRole.getPermissionPreset());
    }

    @Test
    public void testApplyReadOnlyPresetAndRemoveUnrequestedSpace() {
        User user = user("alice", "alice");
        Mockito.when(this.client.findUserByName("alice")).thenReturn(user);
        Mockito.when(this.auth.getUser("alice")).thenReturn(user);
        Mockito.when(this.graphSpace.listGraphSpace())
               .thenReturn(java.util.Arrays.asList("team", "old"));
        Mockito.when(this.belongService.list(
                             Mockito.eq(this.client), Mockito.anyString(),
                             Mockito.isNull(), Mockito.eq("alice")))
               .thenReturn(Collections.emptyList());
        Mockito.when(this.auth.listSpaceMember("team"))
               .thenReturn(Collections.emptyList());
        Mockito.when(this.auth.listSpaceMember("old"))
               .thenReturn(Collections.singletonList("alice"));
        Mockito.when(this.auth.listSpaceAdmin(Mockito.anyString()))
               .thenReturn(Collections.emptyList());

        this.service.applyPermissionPresets(
                this.client, "alice",
                Collections.singletonList(permission("team", "GS_READ_ONLY")),
                "GS_READ_ONLY");

        Mockito.verify(this.auth).addSpaceMember("alice", "team");
        Mockito.verify(this.graphSpace)
               .setDefaultRole("team", "alice", "observer");
        Mockito.verify(this.auth).delSpaceMember("alice", "old");
    }

    @Test
    public void testNewAccountAppliesOnlyRequestedSpaces() {
        User user = user("u-1", "alice");
        Mockito.when(this.client.findUserByName("alice")).thenReturn(user);
        GraphSpaceUserService service = Mockito.spy(this.service);
        Mockito.doNothing().when(service)
               .applySpacePreset(this.client, "team", "u-1",
                                 "alice",
                                 "GS_READ_ONLY");

        service.applyPermissionPresetsForNewAccount(
                this.client, "alice",
                Collections.singletonList(permission("team", "GS_READ_ONLY")),
                "GS_READ_ONLY");

        Mockito.verify(service).applySpacePreset(
                this.client, "team", "u-1", "alice", "GS_READ_ONLY");
        Mockito.verify(this.graphSpace, Mockito.never()).listGraphSpace();
    }

    @Test
    public void testReconciliationRestoresEarlierGraphSpaces() {
        User user = user("u-1", "alice");
        Mockito.when(this.client.findUserByName("alice")).thenReturn(user);
        Mockito.when(this.auth.getUser("u-1")).thenReturn(user);
        Mockito.when(this.graphSpace.listGraphSpace())
               .thenReturn(Arrays.asList("first", "second"));
        Mockito.when(this.auth.listSpaceMember("first"))
               .thenReturn(Collections.singletonList("alice"), Collections.singletonList("alice"),
                           Collections.emptyList());
        Mockito.when(this.auth.listSpaceMember("second"))
               .thenReturn(Collections.singletonList("alice"));
        Mockito.when(this.belongService.list(
                             Mockito.eq(this.client), Mockito.anyString(),
                             Mockito.isNull(), Mockito.eq("u-1")))
               .thenReturn(Collections.emptyList());
        Mockito.when(this.graphSpace.checkDefaultRole(
                             "first", "alice", "analyst"))
               .thenReturn(false);
        Mockito.when(this.graphSpace.checkDefaultRole(
                             "first", "alice", "observer"))
               .thenReturn(true, false);
        Mockito.when(this.graphSpace.checkDefaultRole(
                             "second", "alice", "analyst"))
               .thenReturn(false);
        Mockito.when(this.graphSpace.checkDefaultRole(
                             "second", "alice", "observer"))
               .thenReturn(false);
        Mockito.when(this.auth.listSpaceAdmin(Mockito.anyString()))
               .thenReturn(Collections.emptyList());
        RuntimeException failure = new RuntimeException("second failed");
        Mockito.when(this.graphSpace.setDefaultRole("second", "alice", "observer"))
               .thenThrow(failure);

        Throwable error = Assert.assertThrows(
                RuntimeException.class,
                () -> this.service.applyPermissionPresets(
                        this.client, "alice",
                        Arrays.asList(
                                permission("first", "GS_READ_ONLY"),
                                permission("second", "GS_READ_ONLY")),
                        "GS_READ_ONLY"));

        Assert.assertSame(failure, error);
        InOrder rollback = Mockito.inOrder(this.auth, this.graphSpace);
        rollback.verify(this.graphSpace).setDefaultRole("second", "alice", "observer");
        rollback.verify(this.auth).addSpaceMember("alice", "first");
        rollback.verify(this.graphSpace)
                .setDefaultRole("first", "alice", "observer");
    }

    @Test
    public void testReconciliationRestoresAdminBeforeCustomRole() {
        User user = user("u-1", "alice");
        BelongEntity custom = BelongEntity.builder()
                                          .id("belong-1")
                                          .userId("u-1")
                                          .roleId("role-1")
                                          .build();
        Mockito.when(this.client.findUserByName("alice")).thenReturn(user);
        Mockito.when(this.auth.getUser("u-1")).thenReturn(user);
        Mockito.when(this.graphSpace.listGraphSpace()).thenReturn(List.of("first", "second"));
        Mockito.when(this.auth.listSpaceAdmin("first"))
               .thenReturn(List.of("alice"), List.of("alice"), Collections.emptyList());
        Mockito.when(this.belongService.capturePresetAssignments(this.client, "first", "u-1"))
               .thenReturn(List.of(custom));
        Mockito.when(this.auth.listSpaceMember("second")).thenReturn(List.of("alice"));
        RuntimeException failure = new RuntimeException("second space failed");
        Mockito.when(this.graphSpace.setDefaultRole("second", "alice", "observer"))
               .thenThrow(failure);

        Throwable error = Assert.assertThrows(
                RuntimeException.class,
                () -> this.service.applyPermissionPresets(
                        this.client, "alice", List.of(permission("second", "GS_READ_ONLY")),
                        "GS_READ_ONLY"));

        Assert.assertSame(failure, error);
        InOrder rollback = Mockito.inOrder(this.auth, this.belongService);
        rollback.verify(this.auth).delSpaceAdmin("alice", "first");
        rollback.verify(this.auth).addSpaceAdmin("alice", "first");
        rollback.verify(this.belongService)
                .restorePresetAssignment(this.client, "first", "u-1", "role-1");
        Mockito.verify(this.auth, Mockito.never()).addSpaceMember("alice", "first");
    }

    @Test
    public void testApplyPresetRestoresCustomRoleBeforeRemovingTemporaryAdmin() {
        User user = user("alice", "alice");
        BelongEntity custom = BelongEntity.builder()
                                          .id("belong-1")
                                          .userId("alice")
                                          .roleId("role-1")
                                          .build();
        Mockito.when(this.auth.listSpaceMember("team"))
               .thenReturn(Collections.emptyList());
        Mockito.when(this.auth.getUser("alice")).thenReturn(user);
        Mockito.when(this.belongService.capturePresetAssignments(this.client, "team", "alice"))
               .thenReturn(List.of(custom));
        Mockito.when(this.auth.listSpaceAdmin("team"))
               .thenReturn(Collections.emptyList(), Collections.emptyList(), List.of("alice"));
        RuntimeException failure = new RuntimeException("role failed");
        Mockito.when(this.graphSpace.setDefaultRole("team", "alice", "analyst"))
               .thenThrow(failure);

        Throwable error = Assert.assertThrows(
                RuntimeException.class,
                () -> this.service.applySpacePreset(this.client, "team", "alice", "alice", "GS_ADMIN"));

        Assert.assertSame(failure, error);
        InOrder rollback = Mockito.inOrder(this.auth, this.belongService);
        rollback.verify(this.auth).addSpaceAdmin("alice", "team");
        rollback.verify(this.belongService).restorePresetAssignment(this.client, "team", "alice", "role-1");
        rollback.verify(this.auth).delSpaceAdmin("alice", "team");
    }

    @Test
    public void testApplyPresetRestoresOriginalAdminAfterAssignmentCheckFails() {
        User user = user("alice", "alice");
        Mockito.when(this.auth.getUser("alice")).thenReturn(user);
        Mockito.when(this.auth.listSpaceMember("team"))
               .thenReturn(Collections.emptyList());
        Mockito.when(this.auth.listSpaceAdmin("team"))
               .thenReturn(List.of("alice"), Collections.emptyList(), Collections.emptyList());
        RuntimeException failure = new RuntimeException("assignment check failed");
        Mockito.doThrow(failure).when(this.belongService)
               .requireUnchangedPresetAssignments(this.client, "team", "alice", List.of());

        Throwable error = Assert.assertThrows(RuntimeException.class,
                () -> this.service.applySpacePreset(this.client, "team", "alice", "alice", "GS_READ_ONLY"));

        Assert.assertSame(failure, error);
        InOrder rollback = Mockito.inOrder(this.auth, this.belongService);
        rollback.verify(this.auth).addSpaceMember("alice", "team");
        rollback.verify(this.belongService)
                .requireUnchangedPresetAssignments(this.client, "team", "alice", List.of());
        rollback.verify(this.auth).addSpaceAdmin("alice", "team");
    }

    @Test
    public void testNewMemberResolvesIdAfterUsernameMembership() {
        User user = user("u-1", "alice");
        Mockito.when(this.auth.listSpaceMember("team"))
               .thenReturn(Collections.emptyList());
        Mockito.when(this.client.findUserByName("alice")).thenReturn(user);
        Mockito.when(this.belongService.list(
                             this.client, "team", null, "u-1"))
               .thenReturn(Collections.emptyList());
        Mockito.when(this.auth.listSpaceAdmin("team"))
               .thenReturn(Collections.emptyList());

        this.service.applySpacePreset(this.client, "team", null, "alice", "GS_READ_ONLY");

        Mockito.verify(this.auth).addSpaceMember("alice", "team");
        Mockito.verify(this.client).findUserByName("alice");
        Mockito.verify(this.graphSpace)
               .setDefaultRole("team", "alice", "observer");
    }

    @Test
    public void testApplyAdminPresetAddsManagementAndWriteAccess() {
        User user = user("alice", "alice");
        Mockito.when(this.auth.getUser("alice")).thenReturn(user);
        Mockito.when(this.belongService.list(
                             this.client, "team", null, "alice"))
               .thenReturn(Collections.emptyList());
        Mockito.when(this.auth.listSpaceMember("team"))
               .thenReturn(Collections.emptyList());
        Mockito.when(this.auth.listSpaceAdmin("team"))
               .thenReturn(Collections.emptyList());

        this.service.applySpacePreset(this.client, "team", "alice",
                                      "alice",
                                      "GS_ADMIN");

        Mockito.verify(this.auth).addSpaceMember("alice", "team");
        Mockito.verify(this.auth).addSpaceAdmin("alice", "team");
        Mockito.verify(this.graphSpace)
               .setDefaultRole("team", "alice", "analyst");
    }

    @Test
    public void testApplyReadWritePresetRemovesAdminAccess() {
        User user = user("alice", "alice");
        Mockito.when(this.auth.getUser("alice")).thenReturn(user);
        Mockito.when(this.belongService.list(
                             this.client, "team", null, "alice"))
               .thenReturn(Collections.emptyList());
        Mockito.when(this.auth.listSpaceMember("team"))
               .thenReturn(Collections.singletonList("alice"));
        Mockito.when(this.auth.listSpaceAdmin("team"))
               .thenReturn(Collections.singletonList("alice"));

        this.service.applySpacePreset(this.client, "team", "alice",
                                      "alice",
                                      "GS_READ_WRITE");

        Mockito.verify(this.auth).delSpaceAdmin("alice", "team");
        Mockito.verify(this.graphSpace)
               .setDefaultRole("team", "alice", "analyst");
        Mockito.verify(this.auth, Mockito.never())
               .addSpaceMember(Mockito.anyString(), Mockito.anyString());
    }

    @Test
    public void testApplyPresetAddsMemberBeforeScopedUserRead() {
        User user = user("alice", "alice");
        Mockito.when(this.auth.listSpaceMember("team"))
               .thenReturn(Collections.emptyList());
        Mockito.when(this.auth.getUser("alice")).thenReturn(user);
        Mockito.when(this.belongService.capturePresetAssignments(this.client, "team", "alice"))
               .thenReturn(Collections.emptyList());
        Mockito.when(this.auth.listSpaceAdmin("team"))
               .thenReturn(Collections.emptyList());

        this.service.applySpacePreset(this.client, "team", "alice",
                                      "alice",
                                      "GS_READ_ONLY");

        InOrder order = Mockito.inOrder(this.auth);
        order.verify(this.auth).addSpaceMember("alice", "team");
        order.verify(this.auth).getUser("alice");
        Mockito.verify(this.graphSpace)
               .setDefaultRole("team", "alice", "observer");
    }

    @Test
    public void testApplyPresetRollsBackBootstrapMemberOnUserReadFailure() {
        Mockito.when(this.auth.listSpaceMember("team"))
               .thenReturn(Collections.emptyList())
               .thenReturn(Collections.singletonList("alice"));
        Mockito.when(this.auth.getUser("alice"))
               .thenThrow(new RuntimeException("read failed"));

        Assert.assertThrows(RuntimeException.class,
                            () -> this.service.applySpacePreset(
                                    this.client, "team", "alice",
                                    "alice",
                                    "GS_READ_ONLY"));

        InOrder order = Mockito.inOrder(this.auth);
        order.verify(this.auth).addSpaceMember("alice", "team");
        order.verify(this.auth).getUser("alice");
        order.verify(this.auth).delSpaceMember("alice", "team");
    }

    @Test
    public void testApplyPresetReconcilesMemberAfterLostAddResponse() {
        Mockito.when(this.auth.listSpaceMember("team"))
               .thenReturn(Collections.emptyList())
               .thenReturn(Collections.singletonList("alice"));
        Mockito.when(this.auth.addSpaceMember("alice", "team"))
               .thenThrow(new RuntimeException("response lost"));

        Assert.assertThrows(RuntimeException.class,
                            () -> this.service.applySpacePreset(
                                    this.client, "team", "alice",
                                    "alice",
                                    "GS_READ_ONLY"));

        Mockito.verify(this.auth).delSpaceMember("alice", "team");
        Mockito.verify(this.auth, Mockito.never()).getUser("alice");
    }

    @Test
    public void testApplyPresetExplainsMissingAccount() {
        Mockito.when(this.auth.listSpaceMember("team"))
               .thenReturn(Collections.emptyList());
        Mockito.when(this.auth.addSpaceMember("missing", "team"))
               .thenThrow(new RuntimeException(
                       "The user or group is not exist"));

        ParameterizedException error = null;
        try {
            this.service.applySpacePreset(this.client, "team", null,
                                          "missing", "GS_READ_ONLY");
        } catch (ParameterizedException e) {
            error = e;
        }

        Assert.assertNotNull(error);
        Assert.assertEquals("auth.account.not-exist", error.getMessage());
        Mockito.verify(this.client, Mockito.never())
               .findUserByName(Mockito.anyString());
    }

    @Test
    public void testApplyPresetRollsBackMemberOnDefaultRoleFailure() {
        User user = user("alice", "alice");
        Mockito.when(this.auth.listSpaceMember("team"))
               .thenReturn(Collections.emptyList())
               .thenReturn(Collections.singletonList("alice"));
        Mockito.when(this.auth.getUser("alice")).thenReturn(user);
        Mockito.when(this.belongService.capturePresetAssignments(this.client, "team", "alice"))
               .thenReturn(Collections.emptyList());
        Mockito.when(this.auth.listSpaceAdmin("team"))
               .thenReturn(Collections.emptyList());
        Mockito.when(this.graphSpace.setDefaultRole(
                             "team", "alice", "observer"))
               .thenThrow(new RuntimeException("role failed"));

        Assert.assertThrows(RuntimeException.class,
                            () -> this.service.applySpacePreset(
                                    this.client, "team", "alice",
                                    "alice",
                                    "GS_READ_ONLY"));

        InOrder order = Mockito.inOrder(this.auth, this.graphSpace);
        order.verify(this.auth).addSpaceMember("alice", "team");
        order.verify(this.auth).getUser("alice");
        order.verify(this.graphSpace)
             .setDefaultRole("team", "alice", "observer");
        order.verify(this.auth).delSpaceMember("alice", "team");
    }

    @Test
    public void testApplyAdminPresetRollsBackAdminAndMemberOnRoleFailure() {
        User user = user("alice", "alice");
        Mockito.when(this.auth.listSpaceMember("team"))
               .thenReturn(Collections.emptyList())
               .thenReturn(Collections.singletonList("alice"));
        Mockito.when(this.auth.getUser("alice")).thenReturn(user);
        Mockito.when(this.belongService.capturePresetAssignments(this.client, "team", "alice"))
               .thenReturn(Collections.emptyList());
        Mockito.when(this.auth.listSpaceAdmin("team"))
               .thenReturn(Collections.emptyList(), Collections.emptyList(), List.of("alice"));
        Mockito.when(this.graphSpace.setDefaultRole(
                             "team", "alice", "analyst"))
               .thenThrow(new RuntimeException("role failed"));

        Assert.assertThrows(RuntimeException.class,
                            () -> this.service.applySpacePreset(
                                    this.client, "team", "alice",
                                    "alice",
                                    "GS_ADMIN"));

        InOrder order = Mockito.inOrder(this.auth, this.graphSpace);
        order.verify(this.auth).addSpaceMember("alice", "team");
        order.verify(this.auth).getUser("alice");
        order.verify(this.auth).addSpaceAdmin("alice", "team");
        order.verify(this.graphSpace)
             .setDefaultRole("team", "alice", "analyst");
        order.verify(this.auth).delSpaceAdmin("alice", "team");
        order.verify(this.auth).delSpaceMember("alice", "team");
    }

    @Test
    public void testApplyAdminPresetRestoresAdminDisplacedByMembership() {
        Mockito.when(this.auth.listSpaceMember("team"))
               .thenReturn(Collections.emptyList());
        Mockito.when(this.auth.listSpaceAdmin("team"))
               .thenReturn(List.of("alice"), Collections.emptyList());
        Mockito.when(this.auth.getUser("alice")).thenReturn(user("alice", "alice"));
        Mockito.when(this.belongService.capturePresetAssignments(this.client, "team", "alice"))
               .thenReturn(Collections.emptyList());
        Mockito.when(this.graphSpace.setDefaultRole("team", "alice", "analyst"))
               .thenReturn(Collections.emptyMap());

        this.service.applySpacePreset(this.client, "team", "alice", "alice", "GS_ADMIN");

        InOrder order = Mockito.inOrder(this.auth, this.graphSpace);
        order.verify(this.auth).listSpaceAdmin("team");
        order.verify(this.auth).addSpaceMember("alice", "team");
        order.verify(this.auth).addSpaceAdmin("alice", "team");
        order.verify(this.graphSpace).setDefaultRole("team", "alice", "analyst");
    }

    @Test
    public void testApplyPresetRestoresExistingAdminStateOnFailure() {
        User user = user("alice", "alice");
        BelongEntity custom = BelongEntity.builder()
                                          .id("belong-1")
                                          .userId("alice")
                                          .roleId("role-1")
                                          .build();
        Mockito.when(this.auth.listSpaceMember("team"))
               .thenReturn(Collections.emptyList());
        Mockito.when(this.auth.getUser("alice")).thenReturn(user);
        Mockito.when(this.belongService.capturePresetAssignments(this.client, "team", "alice"))
               .thenReturn(List.of(custom));
        Mockito.when(this.graphSpace.checkDefaultRole(
                             "team", "alice", "analyst"))
               .thenReturn(true, false);
        Mockito.when(this.graphSpace.checkDefaultRole(
                             "team", "alice", "observer"))
               .thenReturn(false);
        Mockito.when(this.auth.listSpaceAdmin("team"))
               .thenReturn(Collections.singletonList("alice"))
               .thenReturn(Collections.emptyList(), Collections.emptyList());
        Mockito.when(this.graphSpace.setDefaultRole(
                             "team", "alice", "analyst"))
               .thenThrow(new RuntimeException("role failed"))
               .thenReturn(Collections.emptyMap());

        Assert.assertThrows(RuntimeException.class,
                            () -> this.service.applySpacePreset(
                                    this.client, "team", "alice",
                                    "alice",
                                    "GS_READ_WRITE"));

        Mockito.verify(this.belongService)
               .restorePresetAssignment(this.client, "team", "alice", "role-1");
        Mockito.verify(this.graphSpace, Mockito.times(2))
               .setDefaultRole("team", "alice", "analyst");
        Mockito.verify(this.auth).addSpaceAdmin("alice", "team");
        Mockito.verify(this.auth, Mockito.never()).delSpaceAdmin("alice", "team");
        Mockito.verify(this.auth, Mockito.never())
               .delSpaceMember(Mockito.anyString(), Mockito.anyString());
    }

    @Test
    public void testApplyPresetContinuesRestoringCustomRolesAfterFailure() {
        User user = user("alice", "alice");
        BelongEntity first = BelongEntity.builder()
                                         .id("belong-1")
                                         .userId("alice")
                                         .roleId("role-1")
                                         .build();
        BelongEntity second = BelongEntity.builder()
                                          .id("belong-2")
                                          .userId("alice")
                                          .roleId("role-2")
                                          .build();
        Mockito.when(this.auth.listSpaceMember("team"))
               .thenReturn(Collections.singletonList("alice"));
        Mockito.when(this.auth.getUser("alice")).thenReturn(user);
        Mockito.when(this.belongService.capturePresetAssignments(this.client, "team", "alice"))
               .thenReturn(List.of(first, second));
        Mockito.when(this.graphSpace.checkDefaultRole(
                             "team", "alice", "analyst"))
               .thenReturn(false);
        Mockito.when(this.graphSpace.checkDefaultRole(
                             "team", "alice", "observer"))
               .thenReturn(false);
        Mockito.when(this.auth.listSpaceAdmin("team"))
               .thenReturn(Collections.emptyList());
        Mockito.when(this.graphSpace.setDefaultRole(
                             "team", "alice", "observer"))
               .thenThrow(new RuntimeException("role failed"));
        Mockito.doThrow(new RuntimeException("first restore failed"))
               .when(this.belongService)
               .restorePresetAssignment(this.client, "team", "alice", "role-1");

        Assert.assertThrows(RuntimeException.class,
                            () -> this.service.applySpacePreset(
                                    this.client, "team", "alice",
                                    "alice",
                                    "GS_READ_ONLY"));

        Mockito.verify(this.belongService)
               .restorePresetAssignment(this.client, "team", "alice", "role-1");
        Mockito.verify(this.belongService)
               .restorePresetAssignment(this.client, "team", "alice", "role-2");
    }

    @Test
    public void testApplyPresetRemovesRoleCommittedBeforeClientFailure() {
        User user = user("alice", "alice");
        Mockito.when(this.auth.listSpaceMember("team"))
               .thenReturn(Collections.emptyList())
               .thenReturn(Collections.singletonList("alice"));
        Mockito.when(this.auth.getUser("alice")).thenReturn(user);
        Mockito.when(this.belongService.capturePresetAssignments(this.client, "team", "alice"))
               .thenReturn(Collections.emptyList());
        Mockito.when(this.graphSpace.checkDefaultRole(
                             "team", "alice", "analyst"))
               .thenReturn(false);
        Mockito.when(this.graphSpace.checkDefaultRole(
                             "team", "alice", "observer"))
               .thenReturn(false, true);
        Mockito.when(this.auth.listSpaceAdmin("team"))
               .thenReturn(Collections.emptyList());
        Mockito.when(this.graphSpace.setDefaultRole(
                             "team", "alice", "observer"))
               .thenThrow(new RuntimeException("response lost"));

        Assert.assertThrows(RuntimeException.class,
                            () -> this.service.applySpacePreset(
                                    this.client, "team", "alice",
                                    "alice",
                                    "GS_READ_ONLY"));

        Mockito.verify(this.graphSpace)
               .deleteDefaultRole("team", "alice", "observer");
        Mockito.verify(this.auth).delSpaceMember("alice", "team");
    }

    @Test
    public void testRemovePresetCleansEveryGrantType() {
        User user = user("u-1", "alice");
        Belong belong = assignment("belong-1", "team", "u-1", "role-1");
        Mockito.when(this.auth.getUser("u-1")).thenReturn(user);
        Mockito.when(this.belongService.listCustomAssignments(this.client, "team", "u-1"))
               .thenReturn(Collections.singletonList(belong));
        Mockito.when(this.graphSpace.checkDefaultRole(
                             "team", "alice", "analyst"))
               .thenReturn(true);
        Mockito.when(this.graphSpace.checkDefaultRole(
                             "team", "alice", "observer"))
               .thenReturn(true);
        Mockito.when(this.auth.listSpaceAdmin("team"))
               .thenReturn(Collections.singletonList("alice"));
        Mockito.when(this.auth.listSpaceMember("team"))
               .thenReturn(Collections.singletonList("alice"));

        this.service.removeSpacePreset(this.client, "team", "u-1");

        Mockito.verify(this.belongService)
               .deleteAssignments(this.client, "team", Collections.singletonList(belong));
        Mockito.verify(this.graphSpace)
               .deleteDefaultRole("team", "alice", "analyst");
        Mockito.verify(this.graphSpace)
               .deleteDefaultRole("team", "alice", "observer");
        Mockito.verify(this.auth).delSpaceAdmin("alice", "team");
        Mockito.verify(this.auth).delSpaceMember("alice", "team");
    }

    @Test
    public void testDirectPresetStopsBeforeWritesWhenScopedRoleDetailsAreUnavailable() throws Exception {
        MockMvc mvc = this.roleMutationMvc();
        AuthManager scoped = Mockito.mock(AuthManager.class);
        Mockito.when(this.client.auth("team")).thenReturn(scoped);
        Belong grant = assignment("local", "team", "u-1", "reader");
        Mockito.when(scoped.listBelongsByUser("u-1", -1)).thenReturn(List.of(grant));
        Mockito.when(scoped.getGraphSpaceGroup("reader"))
               .thenThrow(new ExternalException(503, "Role details unavailable"));

        directPreset(mvc).andExpect(status().isBadGateway());

        Mockito.verify(scoped).getGraphSpaceGroup("reader");
        Mockito.verify(scoped, Mockito.never()).deleteBelong(Mockito.any());
        Mockito.verify(this.auth, Mockito.never()).listBelongsByUser(Mockito.any(), Mockito.anyInt());
        Mockito.verify(this.auth, Mockito.never()).addSpaceMember(Mockito.anyString(), Mockito.anyString());
        Mockito.verify(this.graphSpace, Mockito.never())
               .setDefaultRole(Mockito.anyString(), Mockito.anyString(), Mockito.anyString());
    }

    @Test
    public void testDirectPresetRollsBackNewMembershipWhenAssignmentCaptureFails() throws Exception {
        MockMvc mvc = this.roleMutationMvc();
        AuthManager scoped = Mockito.mock(AuthManager.class);
        Mockito.when(this.client.auth("team")).thenReturn(scoped);
        Mockito.when(this.auth.listSpaceMember("team")).thenReturn(List.of(), List.of("alice"));
        Mockito.when(scoped.listBelongsByUser("u-1", -1))
               .thenReturn(List.of(assignment("local", "team", "u-1", "reader")));
        Mockito.when(scoped.getGraphSpaceGroup("reader"))
               .thenThrow(new ExternalException(503, "Role details unavailable"));

        directPreset(mvc).andExpect(status().isBadGateway());

        InOrder order = Mockito.inOrder(this.auth, scoped);
        order.verify(this.auth).addSpaceMember("alice", "team");
        order.verify(scoped).getGraphSpaceGroup("reader");
        order.verify(this.auth).delSpaceMember("alice", "team");
        Mockito.verify(scoped, Mockito.never()).deleteBelong(Mockito.any());
        Mockito.verify(this.graphSpace, Mockito.never())
               .setDefaultRole(Mockito.anyString(), Mockito.anyString(), Mockito.anyString());
    }

    @Test
    public void testDirectPresetDeletesInTheTargetSpace() throws Exception {
        MockMvc mvc = this.roleMutationMvc();
        AuthManager scoped = Mockito.mock(AuthManager.class);
        Mockito.when(this.client.auth("team")).thenReturn(scoped);
        Belong grant = assignment("local", "team", "u-1", "reader");
        Mockito.when(scoped.listBelongsByUser("u-1", -1)).thenReturn(List.of(grant));
        Group group = new Group();
        group.setId("reader");
        group.name("~hubble_role:v1:dGVhbQ:00000000000000000000000000000000");
        Mockito.when(scoped.getGraphSpaceGroup("reader")).thenReturn(group);
        Mockito.when(scoped.getBelong("local")).thenReturn(grant);

        directPreset(mvc).andExpect(status().isOk());

        InOrder order = Mockito.inOrder(scoped, this.graphSpace);
        order.verify(scoped).deleteBelong("local");
        order.verify(this.graphSpace).setDefaultRole("team", "alice", "observer");
        Mockito.verify(this.auth, Mockito.never()).deleteBelong(Mockito.any());
    }

    private static ResultActions directPreset(MockMvc mvc) throws Exception {
        String payload = JsonUtil.toJson(Map.of("permission_preset", "GS_READ_ONLY",
                "user_id", "u-1", "username", "alice"));
        return mvc.perform(put("/api/v1.3/graphspaces/team/auth/users/u-1/preset")
                          .contentType(MediaType.APPLICATION_JSON).content(payload));
    }

    @Test
    public void testRevocationUsesFullScopedAssignmentsWhenGroupDetailsAreUnavailable() throws Exception {
        MockMvc mvc = this.roleMutationMvc();
        AuthManager scopedAuth = Mockito.mock(AuthManager.class);
        Mockito.when(this.client.auth("team")).thenReturn(scopedAuth);
        Belong local = assignment("local", "team", "u-1", "reader");
        Belong second = assignment("second", "team", "u-1", "writer");
        Mockito.when(scopedAuth.listBelongsByUser("u-1", -1)).thenReturn(List.of(
                local, second, assignment("other-space", "other", "u-1", "reader"),
                assignment("other-user", "team", "u-2", "reader"),
                assignment("native", "team", "u-1", HugePermission.SPACE_MEMBER.string()),
                JsonUtil.fromJson("{\"id\":\"direct\",\"graphspace\":\"team\",\"user\":\"u-1\"," +
                                  "\"role\":\"analyst\",\"link\":\"ur\"}", Belong.class)));
        Mockito.when(scopedAuth.getBelong("local")).thenReturn(local);
        Mockito.when(scopedAuth.getBelong("second")).thenReturn(second);
        Mockito.when(scopedAuth.getGraphSpaceGroup("reader"))
               .thenThrow(new ExternalException(503, "Role details unavailable"));

        mvc.perform(delete("/api/v1.3/graphspaces/team/auth/users/u-1"))
           .andExpect(status().isOk());

        InOrder order = Mockito.inOrder(this.auth, scopedAuth);
        order.verify(scopedAuth).getBelong("local");
        order.verify(scopedAuth).getBelong("second");
        order.verify(scopedAuth).deleteBelong("local");
        order.verify(scopedAuth).deleteBelong("second");
        order.verify(this.auth).delSpaceMember("alice", "team");
        Mockito.verify(scopedAuth, Mockito.times(2)).deleteBelong(Mockito.any());
        Mockito.verify(scopedAuth, Mockito.never()).getGraphSpaceGroup(Mockito.any());
        Mockito.verify(this.auth, Mockito.never()).listBelongsByUser(Mockito.any(), Mockito.anyInt());
        Mockito.verify(this.auth, Mockito.never()).deleteBelong(Mockito.any());
    }

    @Test
    public void testRevocationChecksAllAssignmentDetailsBeforeWriting() throws Exception {
        MockMvc mvc = this.roleMutationMvc();
        Belong first = assignment("first", "team", "u-1", "reader");
        Belong second = assignment("second", "team", "u-1", "writer");
        Mockito.when(this.auth.listBelongsByUser("u-1", -1)).thenReturn(List.of(first, second));
        Mockito.when(this.auth.getBelong("first")).thenReturn(first);
        Mockito.when(this.auth.getBelong("second"))
               .thenThrow(new ExternalException(503, "Assignment details unavailable"));

        mvc.perform(delete("/api/v1.3/graphspaces/team/auth/users/u-1"))
           .andExpect(status().isServiceUnavailable());

        Mockito.verify(this.auth, Mockito.never()).deleteBelong(Mockito.any());
        Mockito.verify(this.auth, Mockito.never()).delSpaceMember(Mockito.anyString(), Mockito.anyString());
    }

    @Test
    public void testUnknownAssignmentScopeStopsRevocationBeforeWriting() throws Exception {
        MockMvc mvc = this.roleMutationMvc();
        Mockito.when(this.auth.listBelongsByUser("u-1", -1)).thenReturn(List.of(
                assignment("first", "team", "u-1", "reader"),
                assignment("second", null, "u-1", "writer")));

        mvc.perform(delete("/api/v1.3/graphspaces/team/auth/users/u-1"))
           .andExpect(status().isBadGateway());

        Mockito.verify(this.auth, Mockito.never()).getBelong(Mockito.any());
        Mockito.verify(this.auth, Mockito.never()).deleteBelong(Mockito.any());
        Mockito.verify(this.auth, Mockito.never()).delSpaceMember(Mockito.anyString(), Mockito.anyString());
    }

    @Test
    public void testTargetedRoleRevocationKeepsOtherRolesForTheSameUser() {
        Group group = new Group();
        group.setId("reader");
        group.name("~hubble_role:v1:dGVhbQ:00000000000000000000000000000000");
        Mockito.when(this.auth.getGraphSpaceGroup("reader")).thenReturn(group);
        Belong selected = assignment("first", "team", "u-1", "reader");
        Belong untouched = assignment("second", "team", "u-1", "writer");
        Mockito.when(this.auth.listBelongsByUser("u-1", -1)).thenReturn(List.of(selected, untouched));
        Mockito.when(this.auth.getBelong("first")).thenReturn(selected);

        new BelongService().delete(this.client, "team", "reader", "u-1");

        Mockito.verify(this.auth).deleteBelong("first");
        Mockito.verify(this.auth, Mockito.never()).deleteBelong("second");
        Mockito.verify(this.auth, Mockito.never()).getBelong("second");
    }

    @Test
    public void testAccountPresetFailsBeforeAnySpaceWriteWhenLaterRoleDetailIsUnavailable() throws Exception {
        Belong grant = assignment("grant", "retired", "u-1", "reader");
        MockMvc mvc = this.accountPresetMvc(grant);
        AuthManager retired = this.client.auth("retired");
        Mockito.when(retired.getGraphSpaceGroup("reader"))
               .thenThrow(new ExternalException(503, "Role details unavailable"));

        updateAccountPreset(mvc)
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.message").value("auth.role-assignment.snapshot-unavailable"));

        Mockito.verify(retired).getGraphSpaceGroup("reader");
        Mockito.verify(retired, Mockito.never()).deleteBelong(Mockito.any());
        Mockito.verify(retired, Mockito.never()).createBelong(Mockito.any());
        Mockito.verify(this.auth, Mockito.never()).addSpaceMember(Mockito.anyString(), Mockito.anyString());
        Mockito.verify(this.auth, Mockito.never()).delSpaceMember(Mockito.anyString(), Mockito.anyString());
        Mockito.verify(this.auth, Mockito.never()).addSpaceAdmin(Mockito.anyString(), Mockito.anyString());
        Mockito.verify(this.auth, Mockito.never()).delSpaceAdmin(Mockito.anyString(), Mockito.anyString());
        Mockito.verify(this.graphSpace, Mockito.never())
               .setDefaultRole(Mockito.anyString(), Mockito.anyString(), Mockito.anyString());
        Mockito.verify(this.graphSpace, Mockito.never())
               .deleteDefaultRole(Mockito.anyString(), Mockito.anyString(), Mockito.anyString());
    }

    @Test
    public void testAccountPresetUsesCheckedSnapshotForLegacyAssignmentRemoval() throws Exception {
        Belong grant = assignment("grant", "retired", "u-1", "reader");
        MockMvc mvc = this.accountPresetMvc(grant);
        this.stubLegacyRetiredGrant(grant);

        updateAccountPreset(mvc).andExpect(status().isOk());

        AuthManager retired = this.client.auth("retired");
        Mockito.verify(retired, Mockito.times(2)).listBelongsByUser("u-1", -1);
        Mockito.verify(retired).deleteBelong("grant");
        Mockito.verify(this.auth, Mockito.never()).listBelongsByUser(Mockito.any(), Mockito.anyInt());
        Mockito.verify(this.auth, Mockito.never()).getGraphSpaceGroup(Mockito.any());
        Mockito.verify(this.auth, Mockito.never()).deleteBelong(Mockito.any());
        Mockito.verify(this.auth).delSpaceMember("alice", "retired");
        Mockito.verify(this.graphSpace).setDefaultRole("retained", "alice", "observer");
    }

    @Test
    public void testAccountPresetKeepsLegacyGrantRestoreWhenLaterSpaceWriteFails() throws Exception {
        Belong grant = assignment("grant", "retired", "u-1", "reader");
        MockMvc mvc = this.accountPresetMvc(grant);
        this.stubLegacyRetiredGrant(grant);
        Mockito.when(this.graphSpace.listGraphSpace()).thenReturn(List.of("retired", "retained"));
        Mockito.when(this.auth.listSpaceMember("retired"))
               .thenReturn(List.of("alice"), List.of("alice"), List.of());
        Mockito.when(this.graphSpace.setDefaultRole("retained", "alice", "observer"))
               .thenThrow(new ExternalException(503, "Role update unavailable"));

        updateAccountPreset(mvc).andExpect(status().isServiceUnavailable());

        ArgumentCaptor<Belong> restored = ArgumentCaptor.forClass(Belong.class);
        AuthManager retired = this.client.auth("retired");
        InOrder order = Mockito.inOrder(this.auth, retired, this.graphSpace);
        order.verify(retired).deleteBelong("grant");
        order.verify(this.graphSpace).setDefaultRole("retained", "alice", "observer");
        order.verify(this.auth).addSpaceMember("alice", "retired");
        order.verify(retired).createBelong(restored.capture());
        Mockito.verify(this.auth, Mockito.never()).createBelong(Mockito.any());
        Assert.assertEquals("u-1", restored.getValue().user());
        Assert.assertEquals("reader", restored.getValue().group());
        Assert.assertFalse(JsonUtil.toJson(restored.getValue()).contains("\"link\""));
    }

    @Test
    public void testAccountPresetLeavesUnstartedSpaceAloneWhenAssignmentsChangeAfterPreflight() throws Exception {
        Belong grant = assignment("grant", "retired", "u-1", "reader");
        MockMvc mvc = this.accountPresetMvc(grant);
        this.stubLegacyRetiredGrant(grant);
        AuthManager retired = this.client.auth("retired");
        Belong newer = assignment("newer", "retired", "u-1", "editor");
        Mockito.when(retired.listBelongsByUser("u-1", -1)).thenReturn(List.of(grant), List.of(newer));
        Mockito.when(this.graphSpace.checkDefaultRole("retained", "alice", "observer"))
               .thenReturn(false, false, true);

        updateAccountPreset(mvc).andExpect(status().isBadGateway());

        InOrder order = Mockito.inOrder(this.graphSpace);
        order.verify(this.graphSpace).setDefaultRole("retained", "alice", "observer");
        order.verify(this.graphSpace).deleteDefaultRole("retained", "alice", "observer");
        Mockito.verify(retired, Mockito.never()).deleteBelong(Mockito.any());
        Mockito.verify(retired, Mockito.never()).createBelong(Mockito.any());
        Mockito.verify(this.auth, Mockito.never()).delSpaceMember("alice", "retired");
    }

    private void stubLegacyRetiredGrant(Belong grant) {
        AuthManager retired = this.client.auth("retired");
        Group group = new Group();
        group.setId("reader");
        group.name("~hubble_role:v1:cmV0aXJlZA:00000000000000000000000000000000");
        Mockito.when(retired.getGraphSpaceGroup("reader")).thenReturn(group);
        Mockito.when(retired.getBelong("grant")).thenReturn(grant);
    }

    private MockMvc accountPresetMvc(Belong retiredGrant) {
        User account = user("u-1", "alice");
        Mockito.when(this.client.findUserByName("alice")).thenReturn(account);
        Mockito.when(this.auth.getUser("u-1")).thenReturn(account);
        Mockito.when(this.graphSpace.listGraphSpace()).thenReturn(List.of("retained", "retired"));
        Mockito.when(this.auth.listSpaceMember(Mockito.anyString())).thenReturn(List.of("alice"));
        Mockito.when(this.auth.listBelongsByUser("u-1", -1))
               .thenThrow(new ExternalException(404, "Default space has no account assignments"));
        AuthManager retained = Mockito.mock(AuthManager.class);
        AuthManager retired = Mockito.mock(AuthManager.class);
        Mockito.when(this.client.auth("retained")).thenReturn(retained);
        Mockito.when(this.client.auth("retired")).thenReturn(retired);
        Mockito.when(retired.listBelongsByUser("u-1", -1))
               .thenReturn(List.of(retiredGrant), List.of(retiredGrant), List.of());

        UserEntity view = new UserEntity();
        view.setId("u-1");
        view.setName("alice");
        UserService users = Mockito.spy(new UserService());
        Mockito.doReturn(view).when(users).get(this.client, "u-1");
        Mockito.doReturn(true).when(users).isSuperAdmin(this.client);
        HugeConfig config = Mockito.mock(HugeConfig.class);
        Mockito.when(config.get(HubbleOptions.PD_ENABLED)).thenReturn(true);
        ReflectionTestUtils.setField(users, "config", config);
        ReflectionTestUtils.setField(users, "graphSpaceUserService", this.service);

        BelongService assignments = new BelongService();
        ReflectionTestUtils.setField(this.service, "belongService", assignments);
        UserController controller = new UserController() {
            @Override
            protected HugeClient requireAccountManager() {
                return GraphSpaceUserServiceTest.this.client;
            }
        };
        ReflectionTestUtils.setField(controller, "userService", users);
        return mutationMvc(controller);
    }

    private static ResultActions updateAccountPreset(MockMvc mvc)
            throws Exception {
        String payload = JsonUtil.toJson(Map.of("permission_preset", "GS_READ_ONLY",
                "graphspace_permissions", List.of(permission("retained", "GS_READ_ONLY"))));
        return mvc.perform(put("/api/v1.3/auth/users/u-1").contentType(MediaType.APPLICATION_JSON)
                    .sessionAttr(Constant.USERNAME_KEY, "test-manager").content(payload));
    }

    private MockMvc roleMutationMvc() {
        Mockito.when(this.auth.getUser("u-1")).thenReturn(user("u-1", "alice"));
        Mockito.when(this.auth.listSpaceMember("team")).thenReturn(List.of("alice"));
        Mockito.when(this.auth.listSpaceAdmin("team")).thenReturn(List.of());
        ReflectionTestUtils.setField(this.service, "belongService", new BelongService());
        GraphSpaceUserController controller = new GraphSpaceUserController() {
            @Override
            protected HugeClient requireGraphSpaceManager(String graphSpace) {
                return GraphSpaceUserServiceTest.this.client;
            }
        };
        ReflectionTestUtils.setField(controller, "userService", this.service);
        return mutationMvc(controller);
    }

    private static MockMvc mutationMvc(Object controller) {
        ExceptionAdvisor advisor = new ExceptionAdvisor();
        ReflectionTestUtils.setField(advisor, "messageSourceHandler", new MessageSourceHandler() {
            @Override
            public String getMessage(String message, Object... args) {
                return message;
            }
        });
        return MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(advisor, new ResponseAdvisor()).build();
    }

    private static Belong assignment(String id, String scope, String userId, String role) {
        Belong belong = new Belong();
        belong.setId(id);
        belong.graphSpace(scope);
        belong.user(userId);
        belong.group(role);
        return belong;
    }

    private static User user(String id, String name) {
        User user = new User();
        user.setId(id);
        user.name(name);
        return user;
    }

    private static Map<String, String> permission(String graphSpace,
                                                   String preset) {
        Map<String, String> permission = new HashMap<>();
        permission.put("graphspace", graphSpace);
        permission.put("permission_preset", preset);
        return permission;
    }
}
