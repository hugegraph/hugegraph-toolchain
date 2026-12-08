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

import {act, fireEvent, render, screen, waitFor} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import {message} from 'antd';
import {CloneLayer} from './EditLayer';
import * as api from '../../api';
import {captureOlapTaskCleanup, clearOlapTasks, getLatestOlapTask, recordOlapTask}
    from '../../modules/algorithm/olapTaskRegistry';
import english from '../../i18n/resources/en-US/modules/pages.json';
import chinese from '../../i18n/resources/zh-CN/modules/pages.json';

let mockLanguage = 'en-US';
const mockTranslate = (key, values) => {
    if (key === 'graph.clone.nickname' || key === 'graph.clone.nickname_suffix') {
        const resource = mockLanguage === 'en-US' ? english : chinese;
        return resource.graph.clone[key.split('.').at(-1)]?.replace('{{nickname}}', values?.nickname) ?? key;
    }
    return key;
};
jest.mock('react-i18next', () => ({
    initReactI18next: {type: '3rdParty', init: jest.fn()},
    useTranslation: () => ({t: mockTranslate}),
}));
jest.mock('../../api', () => ({manage: {getGraph: jest.fn(), cloneGraph: jest.fn()}}));

beforeEach(() => {
    jest.clearAllMocks();
    clearOlapTasks();
    mockLanguage = 'en-US';
    window.matchMedia = jest.fn().mockReturnValue({matches: false,
        addListener: jest.fn(), removeListener: jest.fn()});
    api.manage.getGraph.mockResolvedValue({status: 200, data: {nickname: 'Original'}});
});

afterEach(() => {
    act(() => message.destroy());
    jest.restoreAllMocks();
});

const scopedRequest = expect.objectContaining({
    suppressBusinessErrorToast: true,
    preserveThrottleStatus: true,
    shouldHandleResponseEffects: expect.any(Function),
});

test('submits only schema cloning and leaves unsupported data cloning unavailable', async () => {
    api.manage.cloneGraph.mockResolvedValue({status: 200, data: {name: 'copy'}});
    const refresh = jest.fn();
    render(<CloneLayer open graphspace='DEFAULT' graph='source' onCancel={jest.fn()} refresh={refresh} />);
    expect(screen.getByText('graph.clone.schema_only')).toBeInTheDocument();
    expect(screen.queryByText('graph.clone.schema_data')).not.toBeInTheDocument();
    await userEvent.type(screen.getByLabelText('graph.clone.name'), 'copy');
    const nickname = screen.getByLabelText('graph.clone.nickname_label');
    await userEvent.clear(nickname);
    await userEvent.type(nickname, 'Copy');
    await userEvent.click(screen.getByRole('button', {name: /ok/i}));
    await waitFor(() => expect(api.manage.cloneGraph).toHaveBeenCalledWith('DEFAULT', 'source', {
        graphspace: 'DEFAULT', name: 'copy', nickname: 'Copy', load_data: 0,
    }, scopedRequest));
    await waitFor(() => expect(refresh).toHaveBeenCalled());
});

test('keeps the dialog open after an unsupported or failed server request', async () => {
    api.manage.cloneGraph.mockRejectedValue(new Error('404'));
    const onCancel = jest.fn();
    render(<CloneLayer open graphspace='DEFAULT' graph='source' onCancel={onCancel} refresh={jest.fn()} />);
    await userEvent.type(screen.getByLabelText('graph.clone.name'), 'copy');
    const nickname = screen.getByLabelText('graph.clone.nickname_label');
    await userEvent.clear(nickname);
    await userEvent.type(nickname, 'Copy');
    await userEvent.click(screen.getByRole('button', {name: /ok/i}));
    await waitFor(() => expect(api.manage.cloneGraph).toHaveBeenCalled());
    expect(onCancel).not.toHaveBeenCalled();
    expect(await screen.findByText('graph.clone.failed')).toBeInTheDocument();
});

test('displays a server rejection instead of suggesting an existing graph is a partial clone', async () => {
    api.manage.cloneGraph.mockResolvedValue({status: 400, message: "The graph 'copy' has existed"});
    render(<CloneLayer open graphspace='DEFAULT' graph='source' onCancel={jest.fn()} refresh={jest.fn()} />);
    await userEvent.type(screen.getByLabelText('graph.clone.name'), 'copy');
    await waitFor(() => expect(screen.getByLabelText('graph.clone.nickname_label')).toHaveValue('Original_Copy'));
    await userEvent.click(screen.getByRole('button', {name: /ok/i}));
    expect(await screen.findByText("The graph 'copy' has existed")).toBeInTheDocument();
});

test('explains why a pending deletion blocks cloning to the same name', async () => {
    const previous = captureOlapTaskCleanup('DEFAULT', 'copy');
    previous.start();
    recordOlapTask({graphSpace: 'DEFAULT', graph: 'copy', id: -1, algorithm: 'PageRank'});
    api.manage.cloneGraph.mockResolvedValue({status: 200});
    const onCancel = jest.fn();
    render(<CloneLayer open graphspace='DEFAULT' graph='source' onCancel={onCancel} refresh={jest.fn()} />);
    const name = screen.getByLabelText('graph.clone.name');
    const submit = screen.getByRole('button', {name: /ok/i});
    fireEvent.change(name, {target: {value: 'copy'}});
    await act(async () => fireEvent.click(submit));

    expect(await screen.findByText('graph.form.wait_for_previous_deletion')).toBeInTheDocument();
    expect(api.manage.getGraph).toHaveBeenCalledTimes(1);
    expect(api.manage.cloneGraph).not.toHaveBeenCalled();
    expect(onCancel).not.toHaveBeenCalled();
    expect(submit).not.toHaveClass('ant-btn-loading');
    expect(name).toHaveValue('copy');

    previous.defer();
    api.manage.getGraph.mockResolvedValueOnce({status: 404, message: 'GraphSpace does not exist'})
        .mockResolvedValueOnce({status: 404, data: {graph_absent: true}});
    await act(async () => fireEvent.click(submit));
    expect(api.manage.cloneGraph).not.toHaveBeenCalled();
    expect(getLatestOlapTask('DEFAULT', 'copy', 'PageRank')?.id).toBe(-1);

    await act(async () => fireEvent.click(submit));
    expect(api.manage.cloneGraph).toHaveBeenCalledTimes(1);
    expect(onCancel).toHaveBeenCalledTimes(1);
    expect(getLatestOlapTask('DEFAULT', 'copy', 'PageRank')).toBeUndefined();
});

test.each([false, true])('keeps a clone draft on a rate-limited name reuse check (empty body: %s)', async empty => {
    const previous = captureOlapTaskCleanup('DEFAULT', 'copy');
    previous.defer();
    recordOlapTask({graphSpace: 'DEFAULT', graph: 'copy', id: -1, algorithm: 'PageRank'});
    const lookup = Promise.withResolvers();
    const warning = jest.spyOn(message, 'warning').mockImplementation(() => {});
    const error = jest.spyOn(message, 'error');
    api.manage.getGraph.mockImplementationOnce(async () => ({status: 200, data: {nickname: 'Original'}}))
        .mockImplementationOnce(async (_space, _graph, config) => {
            await lookup.promise;
            warning('throttled');
            return !empty || config?.preserveThrottleStatus ? {status: 429} : undefined;
        });
    const onCancel = jest.fn();
    const refresh = jest.fn();
    render(<CloneLayer open graphspace='DEFAULT' graph='source' onCancel={onCancel} refresh={refresh} />);
    const name = screen.getByLabelText('graph.clone.name');
    const submit = screen.getByRole('button', {name: /ok/i});
    fireEvent.change(name, {target: {value: 'copy'}});
    await act(async () => fireEvent.click(submit));
    expect(submit).toHaveClass('ant-btn-loading');

    await act(async () => lookup.resolve());
    expect(warning).toHaveBeenCalledTimes(1);
    expect(error).not.toHaveBeenCalled();
    expect(api.manage.getGraph).toHaveBeenLastCalledWith('DEFAULT', 'copy',
        expect.objectContaining({preserveThrottleStatus: true}));
    expect(api.manage.cloneGraph).not.toHaveBeenCalled();
    expect(onCancel).not.toHaveBeenCalled();
    expect(refresh).not.toHaveBeenCalled();
    expect(submit).not.toHaveClass('ant-btn-loading');
    expect(name).toHaveValue('copy');
    expect(getLatestOlapTask('DEFAULT', 'copy', 'PageRank')?.id).toBe(-1);
});

test('clones using the stored profile alias when graph detail omits it', async () => {
    api.manage.getGraph.mockResolvedValue({status: 200, data: {name: 'source'}});
    api.manage.cloneGraph.mockResolvedValue({status: 200});
    render(<CloneLayer open graphspace='DEFAULT' graph='source' nickname='Profile_alias'
        onCancel={jest.fn()} refresh={jest.fn()} />);
    await userEvent.type(screen.getByLabelText('graph.clone.name'), 'copy');
    expect(screen.getByLabelText('graph.clone.nickname_label')).toHaveValue('Profile_alias_Copy');
    await userEvent.click(screen.getByRole('button', {name: /ok/i}));
    expect(api.manage.cloneGraph).toHaveBeenCalledWith('DEFAULT', 'source', {
        graphspace: 'DEFAULT', name: 'copy', nickname: 'Profile_alias_Copy', load_data: 0,
    }, scopedRequest);
});

test('keeps the clone draft on an empty rate limit response and invalidates old request effects', async () => {
    const mockError = jest.spyOn(message, 'error');
    const reply = Promise.withResolvers();
    api.manage.cloneGraph.mockImplementation(async (_space, _graph, _data, config) => {
        await reply.promise;
        return config?.preserveThrottleStatus ? {status: 429} : undefined;
    });
    const refresh = jest.fn();
    const onCancel = jest.fn();
    const editor = (space, graph) =>
        <CloneLayer open graphspace={space} graph={graph} onCancel={onCancel} refresh={refresh} />;
    const view = render(editor('DEFAULT', 'source'));
    await userEvent.type(screen.getByLabelText('graph.clone.name'), 'copy');
    const submit = screen.getByRole('button', {name: /ok/i});
    await userEvent.click(submit);
    await waitFor(() => expect(api.manage.cloneGraph).toHaveBeenCalledTimes(1));
    const config = api.manage.cloneGraph.mock.calls[0][3];
    expect(config).toEqual(scopedRequest);
    expect(config.shouldHandleResponseEffects()).toBe(true);

    await act(async () => reply.resolve());
    expect(screen.getByLabelText('graph.clone.name')).toHaveValue('copy');
    expect(submit).not.toHaveClass('ant-btn-loading');
    expect(mockError).not.toHaveBeenCalled();
    expect(refresh).not.toHaveBeenCalled();
    expect(onCancel).not.toHaveBeenCalled();
    view.rerender(editor('other_space', 'other'));
    expect(config.shouldHandleResponseEffects()).toBe(false);
});

test('a successful clone after closure refreshes without changing a reopened dialog', async () => {
    let resolveClone;
    api.manage.cloneGraph.mockReturnValue(new Promise(resolve => { resolveClone = resolve; }));
    const onCancel = jest.fn();
    const refresh = jest.fn();
    const view = render(<CloneLayer open graphspace='DEFAULT' graph='source' onCancel={onCancel} refresh={refresh} />);
    await userEvent.type(screen.getByLabelText('graph.clone.name'), 'copy');
    await waitFor(() => expect(screen.getByLabelText('graph.clone.nickname_label')).toHaveValue('Original_Copy'));
    await userEvent.click(screen.getByRole('button', {name: /ok/i}));
    await waitFor(() => expect(api.manage.cloneGraph).toHaveBeenCalled());
    view.rerender(<CloneLayer open={false} graphspace='DEFAULT' graph='source' onCancel={onCancel} refresh={refresh} />);
    view.rerender(<CloneLayer open graphspace='DEFAULT' graph='other' onCancel={onCancel} refresh={refresh} />);
    await userEvent.type(screen.getByLabelText('graph.clone.name'), 'next');
    await act(async () => resolveClone({status: 200, data: {name: 'copy'}}));
    expect(onCancel).not.toHaveBeenCalled();
    expect(refresh).toHaveBeenCalledTimes(1);
    expect(screen.getByLabelText('graph.clone.name')).toHaveValue('next');
});

test('keeps a valid card alias after invalid graph detail settles', async () => {
    const detail = Promise.withResolvers();
    api.manage.getGraph.mockReturnValue(detail.promise);
    api.manage.cloneGraph.mockResolvedValue({status: 200});
    render(<CloneLayer open graphspace='DEFAULT' graph='source' nickname='Profile_alias'
        onCancel={jest.fn()} refresh={jest.fn()} />);

    const nickname = screen.getByLabelText('graph.clone.nickname_label');
    expect(nickname).toHaveValue('Profile_alias_Copy');
    await act(async () => detail.resolve({status: 200, data: {nickname: 'Legacy alias'}}));
    expect(nickname).toHaveValue('Profile_alias_Copy');
});

test.each([
    ['en-US', 'A'.repeat(48), 'A'.repeat(43) + '_Copy'],
    ['zh-CN', '图'.repeat(48), '图'.repeat(46) + '复制'],
    ['en-US', '', 'source_Copy'],
    ['en-US', 'Old alias with spaces', 'source_Copy'],
    ['en-US', '1alias', '1alias_Copy'],
    ['en-US', '_alias', '_alias_Copy'],
])('submits a valid %s default alias for source nickname %s', async (language, nickname, expectedAlias) => {
    mockLanguage = language;
    api.manage.getGraph.mockResolvedValue({status: 200, data: {nickname}});
    api.manage.cloneGraph.mockResolvedValue({status: 200});
    render(<CloneLayer open graphspace='DEFAULT' graph='source' nickname={nickname.includes(' ') || !nickname
        ? undefined : 'Card_alias'} onCancel={jest.fn()} refresh={jest.fn()} />);
    await waitFor(() => expect(screen.getByLabelText('graph.clone.nickname_label')).toHaveValue(expectedAlias));
    await userEvent.type(screen.getByLabelText('graph.clone.name'), 'target');
    await userEvent.click(screen.getByRole('button', {name: /ok/i}));
    await waitFor(() => expect(api.manage.cloneGraph).toHaveBeenCalledWith('DEFAULT', 'source', {
        graphspace: 'DEFAULT', name: 'target', nickname: expectedAlias, load_data: 0,
    }, scopedRequest));
});
