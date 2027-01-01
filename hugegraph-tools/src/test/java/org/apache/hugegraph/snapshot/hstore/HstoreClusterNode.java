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

package org.apache.hugegraph.snapshot.hstore;

import java.nio.file.Path;
import java.util.Objects;

final class HstoreClusterNode {

    private final String service;
    private final String role;
    private final Path dataDirectory;

    HstoreClusterNode(String service, String role, Path dataDirectory) {
        this.service = Objects.requireNonNull(service, "service");
        this.role = Objects.requireNonNull(role, "role");
        if (this.service.trim().isEmpty() || this.role.trim().isEmpty()) {
            throw new IllegalArgumentException(
                    "Cluster service and role must not be blank");
        }
        this.dataDirectory = Objects.requireNonNull(dataDirectory,
                                                   "data directory")
                                    .toAbsolutePath().normalize();
    }

    String service() {
        return this.service;
    }

    String role() {
        return this.role;
    }

    Path dataDirectory() {
        return this.dataDirectory;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }
        if (!(object instanceof HstoreClusterNode)) {
            return false;
        }
        HstoreClusterNode other = (HstoreClusterNode) object;
        return this.service.equals(other.service) &&
               this.role.equals(other.role) &&
               this.dataDirectory.equals(other.dataDirectory);
    }

    @Override
    public int hashCode() {
        return Objects.hash(this.service, this.role, this.dataDirectory);
    }
}
