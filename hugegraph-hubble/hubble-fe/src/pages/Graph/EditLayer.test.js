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

import fs from 'fs';
import path from 'path';
import {act, fireEvent, render, screen, waitFor, within} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import {message} from 'antd';
import {EditLayer, validateGraphFields, ViewLayer} from './EditLayer';
import * as api from '../../api';
import {BUILTIN_SCHEMA_TEMPLATES} from '../Schema/builtinSchemaTemplates';
import {captureOlapTaskCleanup, clearOlapTasks, getLatestOlapTask, recordOlapTask}
    from '../../modules/algorithm/olapTaskRegistry';

jest.mock('react-i18next', () => ({
    initReactI18next: {type: '3rdParty', init: jest.fn()},
    useTranslation: () => ({t: key => key}),
}));

jest.mock('../../api', () => ({
    manage: {
        getGraphSchema: jest.fn(),
        exportSchema: jest.fn(),
        getSchemaList: jest.fn(),
        getSchema: jest.fn(),
        addSchema: jest.fn(),
        addGraphSchema: jest.fn(),
        addGraph: jest.fn(),
        loadSampleGraph: jest.fn(),
        getGraph: jest.fn(),
        updateGraph: jest.fn(),
    },
}));

beforeEach(() => {
    jest.clearAllMocks();
    clearOlapTasks();
    Object.values(api.manage).forEach(mock => mock.mockReset());
    jest.spyOn(message, 'success');
    jest.spyOn(message, 'error');
    sessionStorage.setItem('hubble_config_', JSON.stringify({pd_enabled: true}));
    URL.createObjectURL = jest.fn(() => 'blob:schema');
    URL.revokeObjectURL = jest.fn();
    window.matchMedia = jest.fn().mockImplementation(query => ({
        matches: false,
        media: query,
        addListener: jest.fn(),
        removeListener: jest.fn(),
        addEventListener: jest.fn(),
        removeEventListener: jest.fn(),
    }));
});

afterEach(() => {
    act(() => message.destroy());
    jest.restoreAllMocks();
});

const clickCurrentOption = async (combobox, label) => {
    const list = document.getElementById(combobox.getAttribute('aria-controls'));
    expect(list).toBeInTheDocument();
    const popup = list.closest('.ant-select-dropdown');
    expect(popup).toBeInTheDocument();
    await userEvent.click(await within(popup).findByText(label, {
        selector: '.ant-select-item-option-content',
    }));
};

const expectCreateComplete = async (dialog, onCancel, refresh) => {
    await waitFor(() => {
        expect(onCancel).toHaveBeenCalledTimes(1);
        expect(refresh).toHaveBeenCalledTimes(1);
        expect(within(dialog).getByRole('button', {name: 'OK'})).not.toHaveClass('ant-btn-loading');
    });
};

const scopedRequest = expect.objectContaining({
    suppressBusinessErrorToast: true,
    preserveThrottleStatus: true,
    shouldHandleResponseEffects: expect.any(Function),
});

const deferred = () => {
    let resolve;
    const promise = new Promise(onResolve => { resolve = onResolve; });
    return {promise, resolve};
};

test('shows schema and downloads the exported Groovy document', async () => {
    api.manage.getGraphSchema.mockResolvedValue({
        status: 200,
        data: {schema: 'graph.schema().propertyKey("name")'},
    });
    api.manage.exportSchema.mockResolvedValue('schema export');
    const click = jest.spyOn(HTMLAnchorElement.prototype, 'click')
        .mockImplementation(() => {});

    render(
        <ViewLayer
            visible
            onCancel={jest.fn()}
            graphspace='DEFAULT'
            graph='hugegraph'
        />
    );

    expect(await screen.findByText('graph.schema().propertyKey("name")'))
        .toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', {name: 'graph.schema_view.export'}));

    await waitFor(() => expect(api.manage.exportSchema)
        .toHaveBeenCalledWith('DEFAULT', 'hugegraph'));
    await waitFor(() => expect(screen.getByRole('button', {
        name: 'graph.schema_view.export',
    })).not.toHaveClass('ant-btn-loading'));
    expect(URL.createObjectURL).toHaveBeenCalled();
    expect(click).toHaveBeenCalled();
    click.mockRestore();
});

test('keeps schema load failure visible and retries the current graph', async () => {
    api.manage.getGraphSchema
        .mockRejectedValueOnce(new Error('offline'))
        .mockResolvedValueOnce({status: 200, data: {schema: 'recovered'}});

    render(
        <ViewLayer
            visible
            onCancel={jest.fn()}
            graphspace='DEFAULT'
            graph='hugegraph'
        />
    );

    expect(await screen.findByText('graph.schema_view.load_failed')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', {name: 'graph.schema_view.retry'}));
    expect(await screen.findByText('recovered')).toBeInTheDocument();
    expect(api.manage.getGraphSchema).toHaveBeenCalledTimes(2);
});

test('explains template list failure and retries without a silent empty select', async () => {
    api.manage.getSchemaList
        .mockRejectedValueOnce(new Error('offline'))
        .mockResolvedValueOnce({status: 200, data: {records: []}});

    render(
        <EditLayer
            visible
            onCancel={jest.fn()}
            refresh={jest.fn()}
            graphspace='DEFAULT'
        />
    );

    expect(await screen.findByText('graph.form.schema_load_failed')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', {name: 'graph.form.schema_retry'}));
    await waitFor(() => expect(api.manage.getSchemaList).toHaveBeenCalledTimes(2));
    expect(screen.queryByText('graph.form.schema_load_failed')).not.toBeInTheDocument();
    await waitFor(() => expect(screen.getByRole('combobox')).toBeEnabled());
});

test('offers built-in Graph Schema choices and a direct create-template route', async () => {
    api.manage.getSchemaList.mockResolvedValue({status: 200, data: {records: []}});

    render(
        <EditLayer
            visible
            onCancel={jest.fn()}
            refresh={jest.fn()}
            graphspace='DEFAULT'
        />
    );

    expect(await screen.findByRole('link', {name: 'graph.form.schema_create'}))
        .toHaveAttribute('href', '/graphspace/DEFAULT/schema?create=true');
    await waitFor(() => expect(screen.getByRole('combobox')).toBeEnabled());
    await waitFor(() => expect(screen.getByRole('combobox')).toBeEnabled());
    await userEvent.click(screen.getByRole('combobox'));
    expect(screen.getByText('schema_template.builtin.people_network')).toBeInTheDocument();
    expect(screen.getByText('schema_template.builtin.product_catalog')).toBeInTheDocument();
});

test('keeps empty create errors in the form without an unhandled rejection or API call', async () => {
    api.manage.getSchemaList.mockResolvedValue({status: 200, data: {records: []}});
    const unhandledRejection = jest.fn(event => event.preventDefault());
    window.addEventListener('unhandledrejection', unhandledRejection);
    render(
        <EditLayer
            visible
            onCancel={jest.fn()}
            refresh={jest.fn()}
            graphspace='DEFAULT'
        />
    );

    await waitFor(() => expect(screen.getByRole('combobox')).toBeEnabled());
    await userEvent.click(screen.getByRole('button', {name: 'OK'}));

    await waitFor(() => {
        const error = screen.getByText('This field is required');
        const input = screen.getByPlaceholderText('graph.form.name_placeholder');
        expect(error).toBeVisible();
        expect(input).toHaveAttribute('aria-invalid', 'true');
        const descriptions = (input.getAttribute('aria-describedby') || '').split(/\s+/u)
            .map(id => document.getElementById(id)).filter(Boolean);
        expect(descriptions.some(element => element.contains(error))).toBe(true);
    });
    expect(api.manage.addGraph).not.toHaveBeenCalled();
    expect(api.manage.updateGraph).not.toHaveBeenCalled();
    expect(unhandledRejection).not.toHaveBeenCalled();
    window.removeEventListener('unhandledrejection', unhandledRejection);
});

test('reports unexpected validation rejection at the Modal event boundary', async () => {
    api.manage.getSchemaList.mockResolvedValue({status: 200, data: {records: []}});
    const validateForm = jest.fn().mockRejectedValue(new Error('validation failed'));
    const unhandledRejection = jest.fn(event => event.preventDefault());
    const messageError = jest.spyOn(message, 'error').mockImplementation(() => undefined);
    window.addEventListener('unhandledrejection', unhandledRejection);
    render(
        <EditLayer
            visible
            onCancel={jest.fn()}
            refresh={jest.fn()}
            graphspace='DEFAULT'
            validateForm={validateForm}
        />
    );

    await waitFor(() => expect(screen.getByRole('combobox')).toBeEnabled());
    await userEvent.click(screen.getByRole('button', {name: 'OK'}));

    await waitFor(() => expect(messageError).toHaveBeenCalledWith(
        'common.msg.operation_failed'
    ));
    expect(api.manage.addGraph).not.toHaveBeenCalled();
    expect(api.manage.updateGraph).not.toHaveBeenCalled();
    expect(unhandledRejection).not.toHaveBeenCalled();
    window.removeEventListener('unhandledrejection', unhandledRejection);
    messageError.mockRestore();
});

test('recognizes only Ant Design field-validation rejection as a form error', async () => {
    const form = {
        validateFields: jest.fn().mockRejectedValue({
            errorFields: [{name: ['graph'], errors: ['Required']}],
        }),
    };

    await expect(validateGraphFields(form)).resolves.toBeNull();
});

test('submits a valid create after field validation passes', async () => {
    api.manage.getSchemaList.mockResolvedValue({status: 200, data: {records: []}});
    api.manage.addGraph.mockResolvedValue({status: 200});
    const onCancel = jest.fn();
    const refresh = jest.fn();
    render(
        <EditLayer
            visible
            onCancel={onCancel}
            refresh={refresh}
            graphspace='DEFAULT'
        />
    );
    const dialog = await screen.findByRole('dialog');
    const current = within(dialog);

    await waitFor(() => expect(current.getByRole('combobox')).toBeEnabled());
    fireEvent.change(current.getByPlaceholderText('graph.form.name_placeholder'), {target: {value: 'valid_graph'}});
    await userEvent.click(current.getByRole('button', {name: 'OK'}));

    await waitFor(() => expect(api.manage.addGraph).toHaveBeenCalledWith(
        'DEFAULT',
        expect.objectContaining({
            graph: 'valid_graph',
            auth: false,
            graphspace: 'DEFAULT',
        }),
        scopedRequest
    ));
    await expectCreateComplete(dialog, onCancel, refresh);
});

test('keeps the create draft on an empty rate limit response without a second error', async () => {
    api.manage.getSchemaList.mockResolvedValue({status: 200, data: {records: []}});
    const allowed = jest.fn(() => true);
    const response = deferred();
    api.manage.addGraph.mockImplementation(async (_, _data, config) => {
        await response.promise;
        return config?.preserveThrottleStatus ? {status: 429} : undefined;
    });
    const refresh = jest.fn();
    const onCancel = jest.fn();
    render(<EditLayer visible graphspace='DEFAULT' refresh={refresh} onCancel={onCancel}
        isSubmissionAllowed={allowed} />);
    const dialog = within(await screen.findByRole('dialog'));
    const graph = dialog.getByPlaceholderText('graph.form.name_placeholder');
    const submit = dialog.getByRole('button', {name: 'OK'});
    fireEvent.change(graph, {target: {value: 'rate_limited_graph'}});
    fireEvent.click(submit);
    await waitFor(() => expect(api.manage.addGraph).toHaveBeenCalledTimes(1));
    const config = api.manage.addGraph.mock.calls[0][2];
    await act(async () => response.resolve());
    expect(config).toEqual(expect.objectContaining({
        suppressBusinessErrorToast: true,
        preserveThrottleStatus: true,
        shouldHandleResponseEffects: expect.any(Function),
    }));
    expect(config.shouldHandleResponseEffects()).toBe(true);
    expect(message.error).not.toHaveBeenCalled();
    expect(refresh).not.toHaveBeenCalled();
    expect(onCancel).not.toHaveBeenCalled();
    expect(submit).not.toHaveClass('ant-btn-loading');
    expect(graph).toHaveValue('rate_limited_graph');
    allowed.mockReturnValue(false);
    expect(config.shouldHandleResponseEffects()).toBe(false);
});

test('verifies the old graph is absent before reusing its name and retains new tasks during create', async () => {
    const previous = captureOlapTaskCleanup('DEFAULT', 'reused_graph');
    previous.start();
    recordOlapTask({graphSpace: 'DEFAULT', graph: 'reused_graph', id: -1, algorithm: 'PageRank'});
    api.manage.getSchemaList.mockResolvedValue({status: 200, data: {records: []}});
    api.manage.getGraph.mockResolvedValueOnce({status: 200})
        .mockResolvedValueOnce({status: 404, message: 'GraphSpace does not exist'})
        .mockResolvedValueOnce({status: 404, data: {graph_absent: true}});
    const create = deferred();
    api.manage.addGraph.mockReturnValue(create.promise);
    const onCancel = jest.fn();
    const refresh = jest.fn();
    render(<EditLayer visible onCancel={onCancel} refresh={refresh} graphspace='DEFAULT' />);
    const dialog = await screen.findByRole('dialog');
    const current = within(dialog);
    await waitFor(() => expect(current.getByRole('combobox')).toBeEnabled());
    fireEvent.change(current.getByPlaceholderText('graph.form.name_placeholder'), {target: {value: 'reused_graph'}});
    const submit = () => act(async () => {
        fireEvent.click(current.getByRole('button', {name: 'OK'}));
    });

    await submit();
    await waitFor(() => expect(message.error)
        .toHaveBeenCalledWith('graph.form.wait_for_previous_deletion'));
    expect(api.manage.addGraph).not.toHaveBeenCalled();
    expect(api.manage.getGraph).not.toHaveBeenCalled();
    expect(getLatestOlapTask('DEFAULT', 'reused_graph', 'PageRank')?.id).toBe(-1);

    previous.defer();
    await submit();
    await waitFor(() => expect(message.error).toHaveBeenCalledTimes(2));
    expect(api.manage.addGraph).not.toHaveBeenCalled();

    await submit();
    await waitFor(() => expect(message.error).toHaveBeenCalledTimes(3));
    expect(api.manage.addGraph).not.toHaveBeenCalled();
    expect(getLatestOlapTask('DEFAULT', 'reused_graph', 'PageRank')?.id).toBe(-1);

    await submit();
    await waitFor(() => expect(api.manage.addGraph).toHaveBeenCalledTimes(1));
    expect(getLatestOlapTask('DEFAULT', 'reused_graph', 'PageRank')).toBeUndefined();
    recordOlapTask({graphSpace: 'DEFAULT', graph: 'reused_graph', id: -2, algorithm: 'PageRank'});
    expect(previous.confirm()).toBe(false);
    await act(async () => create.resolve({status: 200}));
    await expectCreateComplete(dialog, onCancel, refresh);
    expect(getLatestOlapTask('DEFAULT', 'reused_graph', 'PageRank')?.id).toBe(-2);
});

test.each([false, true])('keeps a create draft on a rate-limited name reuse check (empty body: %s)', async empty => {
    const previous = captureOlapTaskCleanup('DEFAULT', 'reused_graph');
    previous.defer();
    recordOlapTask({graphSpace: 'DEFAULT', graph: 'reused_graph', id: -1, algorithm: 'PageRank'});
    api.manage.getSchemaList.mockResolvedValue({status: 200, data: {records: []}});
    const lookup = deferred();
    const warning = jest.spyOn(message, 'warning').mockImplementation(() => {});
    api.manage.getGraph.mockImplementationOnce(async (_space, _graph, config) => {
        await lookup.promise;
        warning('throttled');
        return !empty || config?.preserveThrottleStatus ? {status: 429} : undefined;
    });
    const onCancel = jest.fn();
    const refresh = jest.fn();
    render(<EditLayer visible onCancel={onCancel} refresh={refresh} graphspace='DEFAULT' />);
    const dialog = await screen.findByRole('dialog');
    const current = within(dialog);
    await waitFor(() => expect(current.getByRole('combobox')).toBeEnabled());
    const name = current.getByPlaceholderText('graph.form.name_placeholder');
    const submit = current.getByRole('button', {name: 'OK'});
    fireEvent.change(name, {target: {value: 'reused_graph'}});
    await act(async () => fireEvent.click(submit));
    expect(submit).toHaveClass('ant-btn-loading');

    await act(async () => lookup.resolve());
    expect(warning).toHaveBeenCalledTimes(1);
    expect(message.error).not.toHaveBeenCalled();
    expect(api.manage.getGraph).toHaveBeenCalledWith('DEFAULT', 'reused_graph',
        expect.objectContaining({preserveThrottleStatus: true}));
    expect(api.manage.addGraph).not.toHaveBeenCalled();
    expect(onCancel).not.toHaveBeenCalled();
    expect(refresh).not.toHaveBeenCalled();
    expect(submit).not.toHaveClass('ant-btn-loading');
    expect(name).toHaveValue('reused_graph');
    expect(getLatestOlapTask('DEFAULT', 'reused_graph', 'PageRank')?.id).toBe(-1);
});

test('submits a valid alias update after field validation passes', async () => {
    api.manage.getGraph.mockResolvedValue({
        status: 200,
        data: {name: 'movie_graph', nickname: 'Movies'},
    });
    api.manage.updateGraph.mockResolvedValue({status: 200});
    const onCancel = jest.fn();
    const refresh = jest.fn();
    render(
        <EditLayer
            visible
            onCancel={onCancel}
            refresh={refresh}
            graphspace='DEFAULT'
            graph='movie_graph'
        />
    );

    const alias = screen.getByPlaceholderText('graph.form.nickname_placeholder');
    await waitFor(() => expect(alias).toHaveValue('Movies'));
    await userEvent.clear(alias);
    await userEvent.type(alias, 'Movie_Catalog');
    await userEvent.click(screen.getByRole('button', {name: 'OK'}));

    await waitFor(() => expect(api.manage.updateGraph).toHaveBeenCalledWith(
        'DEFAULT',
        'movie_graph',
        {nickname: 'Movie_Catalog'},
        scopedRequest
    ));
    await waitFor(() => expect(onCancel).toHaveBeenCalled());
    expect(refresh).toHaveBeenCalled();
});

test('recovers from an update request rejection and allows retry', async () => {
    api.manage.getGraph.mockResolvedValue({
        status: 200,
        data: {name: 'movie_graph', nickname: 'Movies'},
    });
    api.manage.updateGraph
        .mockRejectedValueOnce(new Error('offline'))
        .mockResolvedValueOnce({status: 200});
    const onCancel = jest.fn();
    const refresh = jest.fn();
    const unhandledRejection = jest.fn(event => event.preventDefault());
    const messageError = jest.spyOn(message, 'error').mockImplementation(() => undefined);
    window.addEventListener('unhandledrejection', unhandledRejection);
    render(
        <EditLayer
            visible
            onCancel={onCancel}
            refresh={refresh}
            graphspace='DEFAULT'
            graph='movie_graph'
        />
    );

    const alias = screen.getByPlaceholderText('graph.form.nickname_placeholder');
    await waitFor(() => expect(alias).toHaveValue('Movies'));
    await userEvent.clear(alias);
    await userEvent.type(alias, 'Movie_Catalog');
    const confirm = screen.getByRole('button', {name: 'OK'});
    await userEvent.click(confirm);

    await waitFor(() => expect(messageError).toHaveBeenCalledWith(
        'common.msg.operation_failed'
    ));
    expect(confirm).not.toHaveClass('ant-btn-loading');
    expect(onCancel).not.toHaveBeenCalled();
    expect(refresh).not.toHaveBeenCalled();
    expect(unhandledRejection).not.toHaveBeenCalled();

    await userEvent.click(confirm);

    await waitFor(() => expect(api.manage.updateGraph).toHaveBeenCalledTimes(2));
    await waitFor(() => expect(onCancel).toHaveBeenCalled());
    expect(refresh).toHaveBeenCalled();
    window.removeEventListener('unhandledrejection', unhandledRejection);
    messageError.mockRestore();
});

test('preserves typed aliases while loading and ignores a previous graph response', async () => {
    const graphA = deferred();
    const graphB = deferred();
    api.manage.getGraph.mockReturnValueOnce(graphA.promise).mockReturnValueOnce(graphB.promise);
    api.manage.updateGraph.mockResolvedValue({status: 200});
    const editor = (visible, graph) => (
        <EditLayer visible={visible} onCancel={jest.fn()} refresh={jest.fn()} graphspace='DEFAULT' graph={graph} />
    );
    const view = render(editor(true, 'graph_a'));
    expect(screen.getByRole('button', {name: 'OK'})).toBeDisabled();
    view.rerender(editor(false, 'graph_a'));
    view.rerender(editor(true, 'graph_b'));
    const nickname = () => screen.getByPlaceholderText('graph.form.nickname_placeholder');
    await act(async () => fireEvent.change(nickname(), {target: {value: 'Draft_alias'}}));
    expect(screen.getByRole('button', {name: 'OK'})).toBeDisabled();

    await act(async () => graphB.resolve({status: 200, data: {name: 'graph_b', nickname: 'AliasB'}}));
    await act(async () => graphA.resolve({status: 200, data: {name: 'graph_a', nickname: 'AliasA'}}));
    expect(nickname()).toHaveValue('Draft_alias');
    expect(screen.getByPlaceholderText('graph.form.name_placeholder')).toHaveValue('graph_b');
    await userEvent.click(screen.getByRole('button', {name: 'OK'}));
    await waitFor(() => expect(api.manage.updateGraph).toHaveBeenCalledWith(
        'DEFAULT', 'graph_b', {nickname: 'Draft_alias'}, scopedRequest
    ));
});

test('makes the graph detail failure retryable before an alias can be written', async () => {
    api.manage.getGraph.mockResolvedValueOnce({status: 503}).mockResolvedValueOnce({
        status: 200, data: {name: 'graph_a', nickname: 'Saved_alias'},
    });
    render(<EditLayer visible onCancel={jest.fn()} refresh={jest.fn()} graphspace='DEFAULT' graph='graph_a' />);
    expect(await screen.findByText('graph.form.detail_load_failed')).toBeInTheDocument();
    expect(screen.getByRole('button', {name: 'OK'})).toBeDisabled();
    expect(api.manage.updateGraph).not.toHaveBeenCalled();
    await userEvent.click(screen.getByRole('button', {name: 'graph.form.detail_retry'}));
    await waitFor(() => expect(screen.getByPlaceholderText('graph.form.nickname_placeholder'))
        .toHaveValue('Saved_alias'));
    expect(screen.getByRole('button', {name: 'OK'})).toBeEnabled();
});

test('permits request effects for the open graph editor and drops them after switching scope', async () => {
    const first = deferred();
    api.manage.getGraph.mockReturnValueOnce(first.promise)
        .mockResolvedValue({status: 200, data: {name: 'graph_b', nickname: 'New_alias'}});
    const onCancel = jest.fn();
    const refresh = jest.fn();
    const renderEditor = (graphspace, graph) =>
        <EditLayer visible graphspace={graphspace} graph={graph} onCancel={onCancel} refresh={refresh} />;
    const view = render(renderEditor('first_space', 'graph_a'));
    const config = api.manage.getGraph.mock.calls[0][2];
    expect(config).toEqual(scopedRequest);
    expect(config.shouldHandleResponseEffects()).toBe(true);

    view.rerender(renderEditor('other_space', 'graph_b'));
    expect(config.shouldHandleResponseEffects()).toBe(false);
    await act(async () => first.resolve({status: 403}));
    expect(screen.getByPlaceholderText('graph.form.nickname_placeholder')).toHaveValue('New_alias');
    expect(message.error).not.toHaveBeenCalled();
});

test('refreshes a late confirmed save without changing the reopened graph editor', async () => {
    api.manage.getGraph.mockImplementation(async (_, name) => ({status: 200, data: {name}}));
    const save = deferred();
    api.manage.updateGraph.mockReturnValue(save.promise);
    const refresh = jest.fn();
    const onCancel = jest.fn();
    const editor = (visible, graph) => (
        <EditLayer visible={visible} onCancel={onCancel} refresh={refresh} graphspace='DEFAULT' graph={graph} />
    );
    const view = render(editor(true, 'graph_a'));
    const ok = () => screen.getByRole('button', {name: 'OK'});
    const alias = () => screen.getByPlaceholderText('graph.form.nickname_placeholder');
    await waitFor(() => expect(ok()).toBeEnabled());
    fireEvent.change(alias(), {target: {value: 'Saved_alias'}});
    fireEvent.click(ok());
    await waitFor(() => expect(api.manage.updateGraph).toHaveBeenCalledTimes(1));

    view.rerender(editor(false, 'graph_a'));
    view.rerender(editor(true, 'graph_b'));
    await waitFor(() => expect(ok()).toBeEnabled());
    fireEvent.change(alias(), {target: {value: 'New_draft'}});
    await act(async () => save.resolve({status: 200}));
    expect(refresh).toHaveBeenCalledTimes(1);
    expect(onCancel).not.toHaveBeenCalled();
    expect(alias()).toHaveValue('New_draft');
    expect(screen.getByPlaceholderText('graph.form.name_placeholder')).toHaveValue('graph_b');
});

test('blocks a submission if permission still needs confirmation after validation', async () => {
    api.manage.getGraph.mockResolvedValue({status: 200, data: {name: 'graph_a'}});
    const validation = deferred();
    const validateForm = jest.fn(() => validation.promise);
    const isSubmissionAllowed = jest.fn(() => true);
    const editor = submitDisabled => (
        <EditLayer visible graphspace='DEFAULT' graph='graph_a' onCancel={jest.fn()} refresh={jest.fn()}
            validateForm={validateForm} isSubmissionAllowed={isSubmissionAllowed} submitDisabled={submitDisabled} />
    );
    const view = render(editor(false));
    const ok = () => screen.getByRole('button', {name: 'OK'});
    const alias = screen.getByPlaceholderText('graph.form.nickname_placeholder');
    await waitFor(() => expect(ok()).toBeEnabled());
    fireEvent.change(alias, {target: {value: 'Draft_alias'}});
    fireEvent.click(ok());
    expect(validateForm).toHaveBeenCalledTimes(1);

    isSubmissionAllowed.mockReturnValue(false);
    view.rerender(editor(true));
    await act(async () => validation.resolve({nickname: 'Draft_alias'}));
    expect(ok()).toBeDisabled();
    expect(alias).toHaveValue('Draft_alias');
    expect(api.manage.updateGraph).not.toHaveBeenCalled();
});

test.each(['permissions', 'space', 'identity'])('rechecks %s before creating a graph after its template is saved',
    async changed => {
        const template = deferred();
        api.manage.getSchemaList.mockResolvedValue({status: 200, data: {records: []}});
        api.manage.addSchema.mockReturnValue(template.promise);
        api.manage.addGraph.mockResolvedValue({status: 200});
        const onCancel = jest.fn();
        const refresh = jest.fn();
        const allowed = jest.fn(() => true);
        const validateForm = jest.fn().mockResolvedValue({graph: 'people', schema: 'people_network'});
        const editor = (space, visible, submitDisabled) => (
            <EditLayer visible={visible} graphspace={space} onCancel={onCancel} refresh={refresh}
                validateForm={validateForm} isSubmissionAllowed={allowed} submitDisabled={submitDisabled} />
        );
        const view = render(editor('DEFAULT', true, false));
        const confirm = () => screen.getByRole('button', {name: 'OK'});
        fireEvent.click(confirm());
        await waitFor(() => expect(api.manage.addSchema).toHaveBeenCalledWith(
            'DEFAULT', expect.objectContaining({name: 'people_network'}), expect.any(Object)
        ));

        if (changed === 'space') view.rerender(editor('other', true, false));
        else {
            allowed.mockReturnValue(false);
            view.rerender(editor('DEFAULT', changed === 'permissions', true));
        }
        await act(async () => template.resolve({status: 200}));
        expect(api.manage.addGraph).not.toHaveBeenCalled();
        expect(onCancel).not.toHaveBeenCalled();
        expect(refresh).not.toHaveBeenCalled();
        if (changed === 'permissions') {
            expect(confirm()).toBeDisabled();
            allowed.mockReturnValue(true);
            view.rerender(editor('DEFAULT', true, false));
            expect(confirm()).toBeEnabled();
            expect(confirm()).not.toHaveClass('ant-btn-loading');
        }
    });

test('keeps an accepted graph visible without starting its sample import after permissions change', async () => {
    const graph = deferred();
    api.manage.getSchemaList.mockResolvedValue({status: 200, data: {records: []}});
    api.manage.addGraph.mockReturnValue(graph.promise);
    const allowed = jest.fn(() => true);
    const refresh = jest.fn();
    const onCancel = jest.fn();
    const report = jest.fn();
    const validateForm = jest.fn().mockResolvedValue({graph: 'people', sample: 'hlm'});
    const editor = visible => <EditLayer visible={visible} graphspace='DEFAULT' onCancel={onCancel}
        refresh={refresh} onCreationPartial={report} validateForm={validateForm} isSubmissionAllowed={allowed} />;
    const view = render(editor(true));
    fireEvent.click(screen.getByRole('button', {name: 'OK'}));
    await waitFor(() => expect(api.manage.addGraph).toHaveBeenCalledTimes(1));
    allowed.mockReturnValue(false);
    view.rerender(editor(false));
    await act(async () => graph.resolve({status: 200}));
    expect(api.manage.loadSampleGraph).not.toHaveBeenCalled();
    expect(refresh).toHaveBeenCalledTimes(1);
    expect(onCancel).not.toHaveBeenCalled();
    expect(message.error).not.toHaveBeenCalled();
    expect(report).toHaveBeenCalledWith('graph.form.sample_apply_failed');
});

test.each([
    ['loadSampleGraph', {sample: 'hlm'}, 'graph.form.sample_apply_failed'],
    ['addGraphSchema', {schema: 'people_network'}, 'graph.form.schema_apply_failed'],
])('reports the partial creation after a rate-limited %s and closes the draft', async (method, fields, notice) => {
    sessionStorage.setItem('hubble_config_', JSON.stringify({pd_enabled: false}));
    api.manage.addGraph.mockResolvedValue({status: 200});
    api.manage[method].mockResolvedValue({status: 429, message: 'Rate limited'});
    const report = jest.fn();
    const refresh = jest.fn();
    const onCancel = jest.fn();
    const validateForm = jest.fn().mockResolvedValue({graph: 'people', ...fields});
    render(<EditLayer visible graphspace='DEFAULT' onCancel={onCancel} refresh={refresh}
        onCreationPartial={report} validateForm={validateForm} />);
    fireEvent.click(screen.getByRole('button', {name: 'OK'}));

    await waitFor(() => expect(onCancel).toHaveBeenCalledTimes(1));
    expect(api.manage[method]).toHaveBeenCalledTimes(1);
    expect(api.manage[method].mock.calls[0].at(-1)).toEqual(expect.objectContaining({
        preserveThrottleStatus: true,
        suppressThrottleWarning: true,
    }));
    expect(refresh).toHaveBeenCalledTimes(1);
    expect(report).toHaveBeenCalledTimes(1);
    expect(report).toHaveBeenCalledWith(notice);
    expect(message.error).not.toHaveBeenCalled();
});

test('routes a late rate-limited example import to the original partial-creation reporter', async () => {
    api.manage.getSchemaList.mockResolvedValue({status: 200, data: {records: []}});
    api.manage.addGraph.mockResolvedValue({status: 200});
    const example = deferred();
    api.manage.loadSampleGraph.mockReturnValue(example.promise);
    const original = jest.fn();
    const next = jest.fn();
    const refresh = jest.fn();
    const onCancel = jest.fn();
    const validateForm = jest.fn().mockResolvedValue({graph: 'people', sample: 'hlm'});
    const editor = (graphspace, onCreationPartial) =>
        <EditLayer visible graphspace={graphspace} onCancel={onCancel} refresh={refresh}
            onCreationPartial={onCreationPartial} validateForm={validateForm} />;
    const view = render(editor('DEFAULT', original));
    fireEvent.click(screen.getByRole('button', {name: 'OK'}));
    await waitFor(() => expect(api.manage.loadSampleGraph).toHaveBeenCalledTimes(1));
    const responseConfig = api.manage.loadSampleGraph.mock.calls[0].at(-1);
    expect(responseConfig.shouldHandleResponseEffects()).toBe(true);

    view.rerender(editor('OTHER', next));
    expect(responseConfig.shouldHandleResponseEffects()).toBe(false);
    await act(async () => example.resolve({status: 429}));

    expect(original).toHaveBeenCalledTimes(1);
    expect(original).toHaveBeenCalledWith('graph.form.sample_apply_failed');
    expect(next).not.toHaveBeenCalled();
    expect(refresh).toHaveBeenCalledTimes(1);
    expect(onCancel).not.toHaveBeenCalled();
    expect(message.error).not.toHaveBeenCalled();
});

test('reports that the graph exists when the example API returns a detailed error', async () => {
    api.manage.getSchemaList.mockResolvedValue({status: 200, data: {records: []}});
    api.manage.addGraph.mockResolvedValue({status: 200});
    api.manage.loadSampleGraph.mockResolvedValue({status: 409, message: 'Example schema differs'});
    const report = jest.fn();
    const refresh = jest.fn();
    const validateForm = jest.fn().mockResolvedValue({graph: 'people', sample: 'hlm'});
    render(<EditLayer visible graphspace='DEFAULT' onCancel={jest.fn()} refresh={refresh}
        onCreationPartial={report} validateForm={validateForm} />);
    fireEvent.click(screen.getByRole('button', {name: 'OK'}));
    await waitFor(() => expect(report).toHaveBeenCalledWith('graph.form.sample_apply_failed'));
    expect(refresh).toHaveBeenCalledTimes(1);
    expect(message.error).not.toHaveBeenCalled();
});

test('keeps the stored profile alias when graph detail substitutes the graph name', async () => {
    api.manage.getGraph.mockResolvedValue({status: 200, data: {name: 'graph_a', nickname: 'graph_a'}});
    render(<EditLayer visible onCancel={jest.fn()} refresh={jest.fn()} graphspace='DEFAULT'
        graph='graph_a' nickname='Profile_alias' />);
    await waitFor(() => expect(screen.getByPlaceholderText('graph.form.nickname_placeholder'))
        .toHaveValue('Profile_alias'));
    expect(screen.getByRole('button', {name: 'OK'})).toBeEnabled();
});

test.each([
    ['Legacy alias with spaces', false],
    ['Stale_alias', false],
    ['Stale_alias', true],
])('closes with a profile alias %s and changed back %s without writing', async (nickname, changedBack) => {
    api.manage.getGraph.mockResolvedValue({status: 200, data: {name: 'graph_a'}});
    api.manage.updateGraph.mockResolvedValue({status: 200});
    const onCancel = jest.fn();
    const refresh = jest.fn();
    render(<EditLayer visible onCancel={onCancel} refresh={refresh} graphspace='DEFAULT'
        graph='graph_a' nickname={nickname} />);
    const alias = screen.getByPlaceholderText('graph.form.nickname_placeholder');
    await waitFor(() => expect(alias).toHaveValue(nickname));
    if (changedBack) {
        fireEvent.change(alias, {target: {value: 'Another_alias'}});
        fireEvent.change(alias, {target: {value: nickname}});
    }
    fireEvent.click(screen.getByRole('button', {name: 'OK'}));
    await waitFor(() => expect(onCancel).toHaveBeenCalledTimes(1));
    expect(api.manage.updateGraph).not.toHaveBeenCalled();
    expect(refresh).not.toHaveBeenCalled();
});

test('keeps the resolved update business-error message and resets loading', async () => {
    api.manage.getGraph.mockResolvedValue({
        status: 200,
        data: {name: 'movie_graph', nickname: 'Movies'},
    });
    api.manage.updateGraph.mockResolvedValue({
        status: 409,
        message: 'nickname conflict',
    });
    const onCancel = jest.fn();
    const refresh = jest.fn();
    const messageError = jest.spyOn(message, 'error').mockImplementation(() => undefined);
    render(
        <EditLayer
            visible
            onCancel={onCancel}
            refresh={refresh}
            graphspace='DEFAULT'
            graph='movie_graph'
        />
    );

    const alias = screen.getByPlaceholderText('graph.form.nickname_placeholder');
    await waitFor(() => expect(alias).toHaveValue('Movies'));
    fireEvent.change(alias, {target: {value: 'Movie_Catalog'}});
    const confirm = screen.getByRole('button', {name: 'OK'});
    await userEvent.click(confirm);

    await waitFor(() => expect(messageError).toHaveBeenCalledWith(
        'nickname conflict'
    ));
    expect(confirm).not.toHaveClass('ant-btn-loading');
    expect(onCancel).not.toHaveBeenCalled();
    expect(refresh).not.toHaveBeenCalled();
    messageError.mockRestore();
});

test('persists a selected built-in template before creating the graph', async () => {
    api.manage.getSchemaList.mockResolvedValue({status: 200, data: {records: []}});
    api.manage.addSchema.mockResolvedValue({status: 200});
    api.manage.addGraph.mockResolvedValue({status: 200});

    const onCancel = jest.fn();
    const refresh = jest.fn();
    render(
        <EditLayer
            visible
            onCancel={onCancel}
            refresh={refresh}
            graphspace='DEFAULT'
        />
    );
    const dialog = await screen.findByRole('dialog');
    const current = within(dialog);
    const schema = current.getByRole('combobox', {name: 'graph.form.schema'});
    const confirm = current.getByRole('button', {name: 'OK'});

    await waitFor(() => expect(schema).toBeEnabled());
    fireEvent.change(current.getByPlaceholderText('graph.form.name_placeholder'), {target: {value: 'people'}});
    fireEvent.change(current.getByPlaceholderText('graph.form.nickname_placeholder'), {target: {value: 'People'}});
    await userEvent.click(schema);
    await clickCurrentOption(schema, 'schema_template.builtin.people_network');
    fireEvent.click(confirm);

    await waitFor(() => expect(api.manage.addSchema).toHaveBeenCalledWith(
        'DEFAULT',
        expect.objectContaining({name: 'people_network'}),
        expect.objectContaining({suppressBusinessErrorToast: true})
    ));
    await waitFor(() => expect(api.manage.addGraph).toHaveBeenCalledWith(
        'DEFAULT',
        expect.objectContaining({graph: 'people', schema: 'people_network'}),
        scopedRequest
    ));
    await expectCreateComplete(dialog, onCancel, refresh);
});

test('creates a standalone graph before applying its built-in schema', async () => {
    sessionStorage.setItem('hubble_config_', JSON.stringify({pd_enabled: false}));
    api.manage.getSchemaList.mockRejectedValue(new Error('PD unavailable'));
    api.manage.addGraph.mockResolvedValue({status: 200});
    api.manage.addGraphSchema.mockResolvedValue({status: 200});

    const onCancel = jest.fn();
    const refresh = jest.fn();
    render(
        <EditLayer
            visible
            onCancel={onCancel}
            refresh={refresh}
            graphspace='DEFAULT'
        />
    );
    const dialog = await screen.findByRole('dialog');
    const current = within(dialog);
    const schema = current.getByRole('combobox', {name: 'graph.form.schema'});
    const confirm = current.getByRole('button', {name: 'OK'});

    await waitFor(() => expect(schema).toBeEnabled());
    expect(api.manage.getSchemaList).not.toHaveBeenCalled();
    fireEvent.change(current.getByPlaceholderText('graph.form.name_placeholder'),
        {target: {value: 'standalone_people'}}
    );
    await userEvent.click(schema);
    await clickCurrentOption(schema, 'schema_template.builtin.people_network');
    fireEvent.click(confirm);

    await waitFor(() => expect(api.manage.addGraph).toHaveBeenCalledWith(
        'DEFAULT',
        expect.not.objectContaining({schema: 'people_network'}),
        scopedRequest
    ));
    expect(api.manage.addSchema).not.toHaveBeenCalled();
    await waitFor(() => expect(api.manage.addGraphSchema).toHaveBeenCalledWith(
        'DEFAULT',
        'standalone_people',
        {'schema-groovy': expect.stringContaining('graph.schema().vertexLabel("person")')},
        expect.objectContaining({suppressBusinessErrorToast: true})
    ));
    await expectCreateComplete(dialog, onCancel, refresh);
});

test('refreshes a created standalone graph when its schema application fails', async () => {
    sessionStorage.setItem('hubble_config_', JSON.stringify({pd_enabled: false}));
    api.manage.getSchemaList.mockResolvedValue({status: 200, data: {records: []}});
    api.manage.addGraph.mockResolvedValue({status: 200});
    api.manage.addGraphSchema.mockRejectedValue({
        response: {data: {message: 'schema rejected by server'}},
    });
    const onCancel = jest.fn();
    const refresh = jest.fn();

    render(
        <EditLayer
            visible
            onCancel={onCancel}
            refresh={refresh}
            graphspace='DEFAULT'
        />
    );

    await waitFor(() => expect(screen.getByRole('combobox')).toBeEnabled());
    fireEvent.change(screen.getByPlaceholderText('graph.form.name_placeholder'), {target: {value: 'partial_graph'}});
    await userEvent.click(screen.getByRole('combobox'));
    await userEvent.click(screen.getByText('schema_template.builtin.people_network'));
    fireEvent.click(document.querySelector('.ant-modal-footer .ant-btn-primary'));

    await waitFor(() => expect(onCancel).toHaveBeenCalled());
    expect(refresh).toHaveBeenCalled();
    expect(await screen.findByText('schema rejected by server')).toBeInTheDocument();
});

test('creates without an alias and never copies the graph name into nickname', async () => {
    api.manage.getSchemaList.mockResolvedValue({status: 200, data: {records: []}});
    api.manage.addGraph.mockResolvedValue({status: 200});
    const onCancel = jest.fn();
    const refresh = jest.fn();
    render(
        <EditLayer visible onCancel={onCancel} refresh={refresh} graphspace='DEFAULT' />
    );
    const dialog = await screen.findByRole('dialog');
    const current = within(dialog);
    await waitFor(() => expect(current.getByRole('combobox')).toBeEnabled());
    fireEvent.change(current.getByPlaceholderText('graph.form.name_placeholder'), {target: {value: 'movies'}});
    fireEvent.click(current.getByRole('button', {name: 'OK'}));

    await waitFor(() => {
        expect(api.manage.addGraph).toHaveBeenCalledTimes(1);
        expect(api.manage.addGraph).toHaveBeenCalledWith(
            'DEFAULT', expect.objectContaining({graph: 'movies'}), scopedRequest
        );
    });
    expect(api.manage.addGraph.mock.calls[0][1].nickname).not.toBe('movies');
    await expectCreateComplete(dialog, onCancel, refresh);
});

test('keeps an existing graph path name immutable', async () => {
    api.manage.getGraph.mockResolvedValue({
        status: 200,
        data: {name: 'movie_graph', nickname: 'movie_graph'},
    });
    render(
        <EditLayer
            visible
            onCancel={jest.fn()}
            refresh={jest.fn()}
            graphspace='DEFAULT'
            graph='movie_graph'
        />
    );

    const pathName = screen.getByPlaceholderText('graph.form.name_placeholder');
    await waitFor(() => expect(pathName).toHaveValue('movie_graph'));
    expect(pathName).toBeDisabled();
    const alias = screen.getByPlaceholderText('graph.form.nickname_placeholder');
    expect(alias).toBeEnabled();
    expect(alias).toHaveValue('');
});

test('preserves a real graph alias while editing', async () => {
    api.manage.getGraph.mockResolvedValue({
        status: 200,
        data: {name: 'movie_graph', nickname: 'Movies'},
    });
    render(
        <EditLayer
            visible
            onCancel={jest.fn()}
            refresh={jest.fn()}
            graphspace='DEFAULT'
            graph='movie_graph'
        />
    );
    await waitFor(() => expect(
        screen.getByPlaceholderText('graph.form.nickname_placeholder')
    ).toHaveValue('Movies'));
});

test('retries graph creation after the built-in template was already persisted', async () => {
    api.manage.getSchemaList.mockResolvedValue({status: 200, data: {records: []}});
    api.manage.addSchema
        .mockResolvedValueOnce({status: 200})
        .mockResolvedValueOnce({
            status: 400,
            message: 'Cannot create schema template since it has been created',
        });
    api.manage.getSchema.mockResolvedValue({
        status: 200,
        data: {
            name: 'people_network',
            schema: BUILTIN_SCHEMA_TEMPLATES.people_network,
        },
    });
    api.manage.addGraph
        .mockResolvedValueOnce({status: 400, message: 'graph id unavailable'})
        .mockResolvedValueOnce({status: 200});

    const onCancel = jest.fn();
    const refresh = jest.fn();
    render(
        <EditLayer
            visible
            onCancel={onCancel}
            refresh={refresh}
            graphspace='DEFAULT'
        />
    );
    const dialog = await screen.findByRole('dialog');
    const current = within(dialog);
    const schema = current.getByRole('combobox', {name: 'graph.form.schema'});
    const confirm = current.getByRole('button', {name: 'OK'});

    await waitFor(() => expect(schema).toBeEnabled());
    const graphInput = current.getByPlaceholderText('graph.form.name_placeholder');
    fireEvent.change(graphInput, {target: {value: 'people'}});
    fireEvent.change(current.getByPlaceholderText('graph.form.nickname_placeholder'), {target: {value: 'People'}});
    await userEvent.click(schema);
    await clickCurrentOption(schema, 'schema_template.builtin.people_network');
    fireEvent.click(confirm);
    await waitFor(() => expect(api.manage.addGraph).toHaveBeenNthCalledWith(
        1, 'DEFAULT', expect.objectContaining({graph: 'people', schema: 'people_network'}), scopedRequest
    ));
    await waitFor(() => {
        expect(message.error).toHaveBeenCalledWith('graph id unavailable');
        expect(confirm).not.toHaveClass('ant-btn-loading');
    });

    fireEvent.change(graphInput, {target: {value: 'people_retry'}});
    fireEvent.click(confirm);

    await waitFor(() => expect(api.manage.addGraph).toHaveBeenCalledTimes(2));
    expect(api.manage.getSchema).toHaveBeenCalledWith(
        'DEFAULT',
        'people_network',
        expect.objectContaining({suppressBusinessErrorToast: true})
    );
    expect(api.manage.addGraph.mock.calls[1][1]).toEqual(expect.objectContaining({
        graph: 'people_retry',
        schema: 'people_network',
    }));
    await expectCreateComplete(dialog, onCancel, refresh);
});

test.each(['hlm', 'covid19'])('reuses the Server historical %s template without a false conflict', async name => {
    const source = fs.readFileSync(path.resolve(__dirname,
        '../../../../hubble-be/src/main/java/org/apache/hugegraph/util/GremlinUtil.java'), 'utf8');
    const constant = source.split(`public static final String GREMLIN_${name.toUpperCase()}_SCHEMA =`)[1]
        .split(/;\s*\n/)[0];
    const schemaText = [...constant.matchAll(/"(?:[^"\\]|\\.)*"/g)]
        .map(match => JSON.parse(match[0])).join('');
    api.manage.getSchemaList.mockResolvedValue({status: 200, data: {records: []}});
    api.manage.addSchema.mockResolvedValue({status: 400,
        message: 'Cannot create schema template since it has been created'});
    api.manage.getSchema.mockResolvedValue({status: 200, data: {name, schema: schemaText}});
    api.manage.addGraph.mockResolvedValue({status: 200});
    render(<EditLayer visible onCancel={jest.fn()} refresh={jest.fn()} graphspace='DEFAULT' />);
    const dialog = await screen.findByRole('dialog');
    const current = within(dialog);
    const schema = current.getByRole('combobox', {name: 'graph.form.schema'});
    await waitFor(() => expect(schema).toBeEnabled());
    fireEvent.change(current.getByPlaceholderText('graph.form.name_placeholder'),
        {target: {value: 'historical_graph'}}
    );
    await userEvent.click(schema);
    await clickCurrentOption(schema, `schema_template.builtin.${name}`);
    await userEvent.click(current.getByRole('button', {name: 'OK'}));
    await waitFor(() => expect(api.manage.addGraph).toHaveBeenCalledWith('DEFAULT',
        expect.objectContaining({schema: name}), scopedRequest));
    expect(api.manage.getSchema).toHaveBeenCalledWith('DEFAULT', name, expect.anything());
    expect(screen.queryByText('graph.form.schema_conflict')).not.toBeInTheDocument();
});

test('does not reuse a concurrently created built-in template with different content', async () => {
    api.manage.getSchemaList.mockResolvedValue({status: 200, data: {records: []}});
    api.manage.addSchema.mockResolvedValue({status: 400,
        message: 'Cannot create schema template since it has been created'});
    api.manage.getSchema.mockResolvedValue({status: 200,
        data: {name: 'people_network', schema: 'different schema'}});

    const onCancel = jest.fn();
    const refresh = jest.fn();
    render(
        <EditLayer
            visible
            onCancel={onCancel}
            refresh={refresh}
            graphspace='DEFAULT'
        />
    );
    const dialog = await screen.findByRole('dialog');
    const current = within(dialog);
    const schema = current.getByRole('combobox', {name: 'graph.form.schema'});
    const confirm = current.getByRole('button', {name: 'OK'});

    await waitFor(() => expect(schema).toBeEnabled());
    fireEvent.change(current.getByPlaceholderText('graph.form.name_placeholder'), {target: {value: 'people'}});
    fireEvent.change(current.getByPlaceholderText('graph.form.nickname_placeholder'), {target: {value: 'People'}});
    await userEvent.click(schema);
    await clickCurrentOption(schema, 'schema_template.builtin.people_network');
    fireEvent.click(confirm);

    expect(await screen.findByText('graph.form.schema_conflict')).toBeInTheDocument();
    expect(api.manage.addGraph).not.toHaveBeenCalled();
    expect(api.manage.addSchema).toHaveBeenCalledTimes(1);
});

test.each(['hlm', 'covid19', 'people_network'])(
    'keeps the customized saved %s template selectable without builtin verification', async name => {
        api.manage.getSchemaList.mockResolvedValue({status: 200,
            data: {records: [{name, schema: 'customized user schema'}]}});
        api.manage.addGraph.mockResolvedValue({status: 200});
        render(<EditLayer visible onCancel={jest.fn()} refresh={jest.fn()} graphspace='DEFAULT' />);
        const dialog = await screen.findByRole('dialog');
        const current = within(dialog);
        const schema = current.getByRole('combobox', {name: 'graph.form.schema'});
        await waitFor(() => expect(schema).toBeEnabled());
        fireEvent.change(current.getByPlaceholderText('graph.form.name_placeholder'),
            {target: {value: 'custom_graph'}}
        );
        await userEvent.click(schema);
        expect(screen.queryByText(`schema_template.builtin.${name}`)).not.toBeInTheDocument();
        await clickCurrentOption(schema, name);
        await userEvent.click(current.getByRole('button', {name: 'OK'}));
        await waitFor(() => expect(api.manage.addGraph).toHaveBeenCalledWith('DEFAULT',
            expect.objectContaining({schema: name}), scopedRequest));
        expect(api.manage.addSchema).not.toHaveBeenCalled();
        expect(api.manage.getSchema).not.toHaveBeenCalled();
    }
);

test('does not leak an old graph export failure into the next graph', async () => {
    let rejectOld;
    api.manage.getGraphSchema.mockResolvedValue({
        status: 200, data: {schema: 'schema'},
    });
    api.manage.exportSchema.mockImplementationOnce(() => new Promise((resolve, reject) => {
        rejectOld = reject;
    }));
    const {rerender} = render(
        <ViewLayer visible onCancel={jest.fn()} graphspace='DEFAULT' graph='graph-a' />
    );
    try {
        await screen.findByText('schema');
        fireEvent.click(screen.getByRole('button', {name: 'graph.schema_view.export'}));

        rerender(
            <ViewLayer visible onCancel={jest.fn()} graphspace='DEFAULT' graph='graph-b' />
        );
        await waitFor(() => expect(screen.getByRole('button', {
            name: 'graph.schema_view.export',
        })).toBeEnabled());
        rejectOld(new Error('old offline'));
        await waitFor(() => expect(api.manage.getGraphSchema).toHaveBeenCalledTimes(2));
        expect(screen.queryByText('graph.schema_view.export_failed')).not.toBeInTheDocument();
        expect(screen.getByRole('button', {name: 'graph.schema_view.export'}))
            .not.toHaveClass('ant-btn-loading');
    }
    finally {
        if (rejectOld) {
            await act(async () => rejectOld(new Error('old offline')));
        }
    }
});

test('creates the graph before importing a selected example dataset', async () => {
    api.manage.getSchemaList.mockResolvedValue({status: 200, data: {records: []}});
    const create = deferred();
    const sample = deferred();
    api.manage.addGraph.mockReturnValueOnce(create.promise);
    api.manage.loadSampleGraph.mockReturnValueOnce(sample.promise);
    const onCancel = jest.fn();
    const refresh = jest.fn();
    render(<EditLayer visible onCancel={onCancel} refresh={refresh} graphspace='DEFAULT' />);

    try {
        const dialog = await screen.findByRole('dialog');
        const current = within(dialog);
        const schema = current.getByRole('combobox', {name: 'graph.form.schema'});
        const confirm = current.getByRole('button', {name: 'OK'});
        fireEvent.change(current.getByPlaceholderText('graph.form.name_placeholder'), {target: {value: 'demo_hlm'}});
        await waitFor(() => expect(schema).toBeEnabled());
        await userEvent.click(schema);
        await clickCurrentOption(schema, 'schema_template.builtin.people_network');
        const sampleChoice = current.getByRole('radio', {name: 'graph.form.sample_hlm'});
        await userEvent.click(sampleChoice.closest('label'));
        expect(sampleChoice).toBeChecked();
        expect(current.queryByText('schema_template.builtin.people_network', {
            selector: '.ant-select-content',
        })).not.toBeInTheDocument();
        fireEvent.click(confirm);

        await waitFor(() => {
            expect(api.manage.addGraph).toHaveBeenCalledTimes(1);
            expect(api.manage.addGraph).toHaveBeenCalledWith('DEFAULT', expect.objectContaining({
                graph: 'demo_hlm', auth: false, graphspace: 'DEFAULT',
            }), scopedRequest);
        });
        expect(api.manage.addGraph.mock.calls[0][1]).not.toEqual(
            expect.objectContaining({schema: 'people_network'})
        );
        expect(api.manage.addSchema).not.toHaveBeenCalled();
        expect(api.manage.loadSampleGraph).not.toHaveBeenCalled();
        expect(onCancel).not.toHaveBeenCalled();
        await act(async () => {
            create.resolve({status: 200, data: {name: 'demo_hlm'}});
        });
        await waitFor(() => {
            expect(api.manage.loadSampleGraph).toHaveBeenCalledTimes(1);
            expect(api.manage.loadSampleGraph).toHaveBeenCalledWith(
                'DEFAULT', 'demo_hlm', 'hlm', scopedRequest
            );
        });
        expect(onCancel).not.toHaveBeenCalled();
        expect(refresh).not.toHaveBeenCalled();
        await act(async () => {
            sample.resolve({status: 200, data: {vertices: 14, edges: 15}});
        });
        await expectCreateComplete(dialog, onCancel, refresh);
    }
    finally {
        // Settle controlled responses even when an intermediate assertion fails.
        await act(async () => {
            create.resolve({status: 499});
            sample.resolve({status: 499});
        });
    }
});

test('lets users clear the optional example dataset choice', async () => {
    api.manage.getSchemaList.mockResolvedValue({status: 200, data: {records: []}});
    api.manage.addGraph.mockResolvedValue({status: 200, data: {name: 'empty_graph'}});
    const onCancel = jest.fn();
    const refresh = jest.fn();

    render(
        <EditLayer
            visible
            onCancel={onCancel}
            refresh={refresh}
            graphspace='DEFAULT'
        />
    );
    const dialog = await screen.findByRole('dialog');
    const current = within(dialog);

    fireEvent.change(current.getByPlaceholderText('graph.form.name_placeholder'), {target: {value: 'empty_graph'}});
    await userEvent.click(current.getByRole('radio', {
        name: 'graph.form.sample_hlm',
    }).closest('label'));
    await userEvent.click(current.getByRole('radio', {
        name: 'graph.form.sample_none',
    }).closest('label'));
    fireEvent.click(current.getByRole('button', {name: 'OK'}));

    await waitFor(() => expect(api.manage.addGraph).toHaveBeenCalledWith(
        'DEFAULT', expect.objectContaining({graph: 'empty_graph'}), scopedRequest
    ));
    await expectCreateComplete(dialog, onCancel, refresh);
    expect(api.manage.loadSampleGraph).not.toHaveBeenCalled();

});
