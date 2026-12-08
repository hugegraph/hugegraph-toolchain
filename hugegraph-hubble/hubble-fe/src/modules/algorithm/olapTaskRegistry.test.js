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

import {act, renderHook} from '@testing-library/react';
import {
    beginPendingOlapTask, captureOlapTaskCleanup, clearOlapTasks, clearOlapTasksForGraph, clearOlapTasksForGraphSpace,
    consumeOlapFailure, finishPendingOlapTask, getDeferredOlapTaskCleanup, getDeferredOlapTaskCleanups,
    getLatestOlapTask,
    isPendingOlapTaskValid, recordOlapTask, useOlapTasks, usePendingOlapTasks,
} from './olapTaskRegistry';
import {USER_CHANGE_EVENT} from '../../utils/user';

const space = 'space';
const graph = 'graph';
const start = (algorithm = 'PageRank') => beginPendingOlapTask(space, graph, algorithm);
const finish = (token, id) => finishPendingOlapTask(token, null, {
    graphSpace: space, graph, id, algorithm: token.algorithm,
});
const record = (id, algorithm = 'PageRank') => recordOlapTask({graphSpace: space, graph, id, algorithm});
const latest = (algorithm = 'PageRank') => getLatestOlapTask(space, graph, algorithm);

beforeEach(() => clearOlapTasks());

test('clears the acknowledged graph generation, including submissions that started before the response', () => {
    record(-7);
    const oldPending = start('WCC');
    const deletion = captureOlapTaskCleanup(space, graph);
    finish(start('PageRank'), -9);
    finishPendingOlapTask(start('Triangle Count'), {message: 'old generation warning'});
    const newerPending = start('Louvain');
    const outside = beginPendingOlapTask(space, 'another', 'PageRank');
    recordOlapTask({graphSpace: space, graph: 'another', id: -8, algorithm: 'PageRank'});
    const pending = renderHook(() => usePendingOlapTasks(space, graph));
    const recent = renderHook(() => useOlapTasks(space, graph));
    expect(latest()?.id).toBe(-9);
    expect(pending.result.current).toEqual([oldPending, newerPending]);

    act(() => { expect(deletion.confirm()).toBe(true); });

    expect(pending.result.current).toEqual([]);
    expect(recent.result.current).toEqual([]);
    expect(isPendingOlapTaskValid(outside)).toBe(true);
    expect(getLatestOlapTask(space, 'another', 'PageRank')?.id).toBe(-8);
    expect(latest()).toBeUndefined();
    expect(consumeOlapFailure(space, graph, 'Triangle Count')).toBeUndefined();
    expect(finish(oldPending, -9)).toBe(false);
    expect(finish(newerPending, -10)).toBe(false);
});

test('a confirmed recreation protects new same-name tasks from a stale delete acknowledgment', () => {
    const oldPending = start();
    const deletion = captureOlapTaskCleanup(space, graph);
    const creation = captureOlapTaskCleanup(space, graph);
    expect(deletion.defer()).toBe(true);
    expect(creation.confirm()).toBe(true);
    expect(getDeferredOlapTaskCleanups(space)).toEqual([]);
    expect(finish(oldPending, -7)).toBe(false);

    finish(start('WCC'), -7);
    const newPending = start();
    expect(deletion.confirm()).toBe(false);
    expect(deletion.defer()).toBe(false);
    expect(isPendingOlapTaskValid(newPending)).toBe(true);
    expect(latest('WCC')).toEqual({id: -7, algorithm: 'WCC'});
});

test('defers cleanup without changing tasks until the stored graph absence is confirmed', () => {
    const pending = start();
    record(-7);
    const first = captureOlapTaskCleanup(space, graph);
    const duplicate = captureOlapTaskCleanup(space, graph);
    const other = captureOlapTaskCleanup('other', graph);
    expect(getDeferredOlapTaskCleanups(space)).toEqual([]);
    expect(first.defer()).toBe(true);
    expect(duplicate.defer()).toBe(true);
    expect(other.defer()).toBe(true);

    const [deferred] = getDeferredOlapTaskCleanups(space);
    expect(getDeferredOlapTaskCleanups(space)).toEqual([{graph, confirm: expect.any(Function)}]);
    expect(isPendingOlapTaskValid(pending)).toBe(true);
    expect(latest()?.id).toBe(-7);
    expect(deferred.confirm()).toBe(true);
    expect(deferred.confirm()).toBe(false);
    expect(getDeferredOlapTaskCleanups(space)).toEqual([]);
    expect(getDeferredOlapTaskCleanups('other')).toEqual([{graph, confirm: expect.any(Function)}]);
    expect(isPendingOlapTaskValid(pending)).toBe(false);
    expect(latest()).toBeUndefined();
});

test('does not accept overlapping deletes or reconcile an absence while a delete is in flight', () => {
    record(-7);
    const first = captureOlapTaskCleanup(space, graph);
    const another = captureOlapTaskCleanup(space, graph);
    expect(first.start()).toBe(true);
    expect(another.start()).toBe(false);
    expect(getDeferredOlapTaskCleanups(space)).toEqual([]);
    expect(getDeferredOlapTaskCleanup(space, graph).inFlight).toBe(true);

    expect(first.defer()).toBe(true);
    const [verification] = getDeferredOlapTaskCleanups(space);
    expect(another.start()).toBe(true);
    expect(verification.confirm()).toBe(false);
    expect(latest()?.id).toBe(-7);
    another.discard();
    expect(verification.confirm()).toBe(true);
    expect(latest()).toBeUndefined();
});

test('a delayed absence observation cannot clear tasks after its known failed delete was discarded', () => {
    const deletion = captureOlapTaskCleanup(space, graph);
    expect(deletion.defer()).toBe(true);
    const [verification] = getDeferredOlapTaskCleanups(space);
    deletion.discard();
    record(-20);
    expect(verification.confirm()).toBe(false);
    expect(latest()?.id).toBe(-20);
});

test.each([
    ['identity', () => window.dispatchEvent(new Event(USER_CHANGE_EVENT))],
    ['graph', () => clearOlapTasksForGraph(space, graph)],
    ['graphspace', () => clearOlapTasksForGraphSpace(space)],
])('discards the deferred cleanup after the %s changes', (_kind, invalidate) => {
    const deletion = captureOlapTaskCleanup(space, graph);
    expect(deletion.defer()).toBe(true);
    const [deferred] = getDeferredOlapTaskCleanups(space);
    invalidate();
    record(-20);
    expect(getDeferredOlapTaskCleanups(space)).toEqual([]);
    expect(deferred.confirm()).toBe(false);
    expect(deletion.defer()).toBe(false);
    expect(latest()?.id).toBe(-20);
});

test('another acknowledgment cannot clear tasks recorded after the generation was already invalidated', () => {
    record(-7);
    const older = captureOlapTaskCleanup(space, graph);
    record(-8, 'WCC');
    const newer = captureOlapTaskCleanup(space, graph);
    record(-9, 'Louvain');
    expect(newer.confirm()).toBe(true);
    record(-10, 'PageRank');
    expect(older.confirm()).toBe(false);

    expect(latest()?.id).toBe(-10);
    expect(latest('WCC')).toBeUndefined();
    expect(latest('Louvain')).toBeUndefined();
});
