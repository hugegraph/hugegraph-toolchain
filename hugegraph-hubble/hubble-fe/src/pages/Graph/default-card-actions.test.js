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

import {act, fireEvent, render, renderHook, screen, waitFor, within} from '@testing-library/react';
import {message, Modal} from 'antd';
import Graph from './index';
import * as api from '../../api';
import {clearOlapTasks, recordOlapTask, useOlapTasks} from '../../modules/algorithm/olapTaskRegistry';
import {USER_CHANGE_EVENT} from '../../utils/user';

let mockAuthContext;
let mockGraphspace;
let mockEditorRefresh;
let mockCreationPartial;
let mockClearConfirm;

jest.mock('../../auth/AuthContext', () => ({
    useAuthContext: () => mockAuthContext,
}));

jest.mock('react-i18next', () => ({
    useTranslation: () => ({t: key => key}),
}));

jest.mock('react-router-dom', () => {
    const router = jest.requireActual('react-router-dom');

    return {
        ...router,
        Link: ({children, to}) => <a href={to}>{children}</a>,
        useNavigate: () => jest.fn(),
        useParams: () => ({graphspace: mockGraphspace}),
    };
});

jest.mock('../../api', () => ({
    auth: {getVermeer: jest.fn(async () => ({status: 200, data: {enable: false}}))},
    manage: {
        getGraphSpace: jest.fn(),
        getGraphList: jest.fn(),
        getGraph: jest.fn(),
        clearGraph: jest.fn(),
        delGraph: jest.fn(),
        getDefaultGraph: jest.fn(),
        setDefaultGraph: jest.fn(),
        loadSampleGraph: jest.fn(),
    },
}));

jest.mock('./EditLayer', () => ({
    EditLayer: ({visible, graphspace, graph, nickname, refresh, onCreationPartial, submitDisabled}) => {
        if (!visible) return null;
        mockEditorRefresh = refresh;
        mockCreationPartial = onCreationPartial;
        return <div data-testid='edit-layer'>
            {[graphspace, graph, nickname].join('/')}
            <button disabled={submitDisabled}>submit graph change</button>
        </div>;
    },
    ViewLayer: ({visible, graph}) => visible ? <div data-testid='schema-view'>{graph}</div> : null,
    CloneLayer: ({open, graph}) => open ? <div data-testid='clone-layer'>{graph}</div> : null,
}));

jest.mock('./Card', () => ({item, menus}) => (
    <div data-testid='graph-card-menu'>
        <span>{item.nickname}</span>
        {menus.map(item => (
            <div
                key={item.key}
                role='menuitem'
                aria-disabled={item.disabled || undefined}
                onClick={item.onClick}
            >
                {item.label}
            </div>
        ))}
    </div>
));

jest.mock('./ClearGraphConfirmModal', () => ({open, onConfirm}) => {
    if (!open) return null;
    mockClearConfirm = onConfirm;
    return (
        <button data-testid='clear-confirm-modal' onClick={onConfirm}>
            confirm clear
        </button>
    );
});

const installMatchMedia = () => {
    window.matchMedia = jest.fn().mockImplementation(query => ({
        matches: false,
        media: query,
        onchange: null,
        addListener: jest.fn(),
        removeListener: jest.fn(),
        addEventListener: jest.fn(),
        removeEventListener: jest.fn(),
        dispatchEvent: jest.fn(),
    }));
};

beforeAll(installMatchMedia);

beforeEach(() => {
    jest.clearAllMocks();
    mockGraphspace = 'space';
    mockEditorRefresh = undefined;
    mockCreationPartial = undefined;
    mockClearConfirm = undefined;
    clearOlapTasks();
    api.manage.getGraph.mockReset().mockResolvedValue({status: 200});
    installMatchMedia();
    sessionStorage.setItem('hubble_config_', JSON.stringify({
        pd_enabled: true,
        graph_create_enabled: true,
        schema_clone_enabled: true,
    }));
    mockAuthContext = {
        context: {role: 'SUPERADMIN', scopes: {all_graphspaces: true}},
    };
    api.manage.getGraphSpace.mockResolvedValue({
        status: 200,
        data: {name: 'space', nickname: 'Space'},
    });
    api.manage.getGraphList.mockReset().mockResolvedValue({
        status: 200,
        data: {
            records: [{
                name: 'default-graph',
                nickname: 'Default graph',
                graphspace: 'space',
                default: true,
            }],
            total: 1,
        },
    });
});

test.each([200, 500])('clears only the deleted graph task history after status %i', async status => {
    api.manage.getGraphList.mockResolvedValue({
        status: 200,
        data: {records: [{name: 'graph-a', nickname: 'Graph A', graphspace: 'space'}], total: 1},
    });
    api.manage.delGraph.mockResolvedValue({status});
    recordOlapTask({graphSpace: 'space', graph: 'graph-a', id: -1, algorithm: 'PageRank'});
    recordOlapTask({graphSpace: 'space', graph: 'graph-b', id: -2, algorithm: 'WCC'});
    const {result: deleted} = renderHook(() => useOlapTasks('space', 'graph-a'));
    const {result: other} = renderHook(() => useOlapTasks('space', 'graph-b'));
    const confirm = jest.spyOn(Modal, 'confirm').mockImplementation(() => ({}));
    render(<Graph />);
    const menu = await screen.findByTestId('graph-card-menu');
    fireEvent.click(within(menu).getByText('common.action.delete'));
    expect(confirm).toHaveBeenCalled();
    await act(async () => {
        confirm.mock.calls[0][0].onOk();
        await Promise.resolve();
    });
    expect(api.manage.delGraph).toHaveBeenCalledWith('space', 'graph-a', {
        suppressBusinessErrorToast: true, shouldHandleResponseEffects: expect.any(Function),
        preserveThrottleStatus: true,
    });
    await waitFor(() => expect(deleted.current).toHaveLength(status === 200 ? 0 : 1));
    expect(other.current).toEqual([{id: -2, algorithm: 'WCC'}]);
    confirm.mockRestore();
});

test('refreshes a readable graph list after an unconfirmed delete and keeps the tasks', async () => {
    api.manage.getGraphList.mockResolvedValue({
        status: 200,
        data: {records: [{name: 'graph-a', nickname: 'Graph A', graphspace: 'space'}], total: 1},
    });
    let rejectDelete;
    api.manage.delGraph.mockReturnValue(new Promise((_, reject) => {rejectDelete = reject;}));
    const hide = jest.fn();
    const loading = jest.spyOn(message, 'loading').mockReturnValue(hide);
    const error = jest.spyOn(message, 'error').mockImplementation(() => {});
    const confirm = jest.spyOn(Modal, 'confirm').mockImplementation(() => ({}));
    recordOlapTask({graphSpace: 'space', graph: 'graph-a', id: -1, algorithm: 'PageRank'});
    const {result: history} = renderHook(() => useOlapTasks('space', 'graph-a'));
    try {
        render(<Graph />);
        const menu = await screen.findByTestId('graph-card-menu');
        fireEvent.click(within(menu).getByText('common.action.delete'));
        const deletion = confirm.mock.calls[0][0].onOk();
        expect(deletion?.then).toEqual(expect.any(Function));
        expect(hide).not.toHaveBeenCalled();

        await act(async () => {
            rejectDelete(new Error('connection lost'));
            await deletion;
        });
        expect(hide).toHaveBeenCalledTimes(1);
        expect(error).toHaveBeenCalledTimes(1);
        expect(error).toHaveBeenCalledWith('graph.delete_confirm.unconfirmed');
        expect(api.manage.getGraphList).toHaveBeenCalledTimes(2);
        expect(api.manage.delGraph).toHaveBeenCalledTimes(1);
        expect(history.current).toEqual([{id: -1, algorithm: 'PageRank'}]);
    } finally {
        confirm.mockRestore();
        loading.mockRestore();
        error.mockRestore();
    }
});

test.each([
    [{status: 409, message: 'Graph has active tasks'}, 'Graph has active tasks', 1],
    [{status: 503, message: 'internal failure'}, 'graph.delete_confirm.unconfirmed', 2],
    [{status: 429, message: 'request throttled'}, null, 1],
])('shows at most one applicable page message for delete status %j', async (response, expected, reads) => {
    api.manage.delGraph.mockResolvedValue(response);
    const dismissLoading = jest.fn();
    const loading = jest.spyOn(message, 'loading').mockReturnValue(dismissLoading);
    const error = jest.spyOn(message, 'error').mockImplementation(() => {});
    const confirm = jest.spyOn(Modal, 'confirm').mockImplementation(() => ({}));
    try {
        render(<Graph />);
        fireEvent.click(within(await screen.findByTestId('graph-card-menu')).getByText('common.action.delete'));
        await act(async () => confirm.mock.calls[0][0].onOk());
        expect(dismissLoading).toHaveBeenCalledTimes(1);
        expect(error.mock.calls).toEqual(expected ? [[expected]] : []);
        expect(api.manage.getGraphList).toHaveBeenCalledTimes(reads);
    } finally {
        confirm.mockRestore();
        loading.mockRestore();
        error.mockRestore();
    }
});

test('disables every clear action for the default graph card', async () => {
    render(<Graph />);

    const menu = await screen.findByTestId('graph-card-menu');
    expect(screen.getByRole('radiogroup', {name: 'graph.view_mode'}))
        .toBeInTheDocument();
    const clearSchemaData = screen.getByText('graph.menu.clear_graph');
    const setDefault = screen.getByText('graph.menu.set_default');

    expect(menu).toContainElement(clearSchemaData);
    expect(clearSchemaData.tagName).toBe('SPAN');
    expect(setDefault.tagName).toBe('SPAN');

    fireEvent.click(clearSchemaData);

    await waitFor(() => {
        expect(screen.queryByTestId('clear-confirm-modal')).not.toBeInTheDocument();
    });
    expect(api.manage.clearGraph).not.toHaveBeenCalled();
});

test('offers one conservative graph clear action and calls its canonical API', async () => {
    api.manage.getGraphList.mockResolvedValue({
        status: 200,
        data: {
            records: [{
                name: 'graph-a',
                nickname: 'Graph A',
                graphspace: 'space',
                default: false,
            }],
            total: 1,
        },
    });
    api.manage.clearGraph.mockResolvedValue({status: 200});
    render(<Graph />);

    const menu = await screen.findByTestId('graph-card-menu');
    const clearActions = screen.getAllByText('graph.menu.clear_graph');
    expect(menu).toContainElement(clearActions[0]);
    expect(clearActions).toHaveLength(1);

    fireEvent.click(clearActions[0]);
    fireEvent.click(await screen.findByTestId('clear-confirm-modal'));

    await waitFor(() => expect(api.manage.clearGraph)
        .toHaveBeenCalledWith('space', 'graph-a', {
            suppressBusinessErrorToast: true, preserveThrottleStatus: true,
            shouldHandleResponseEffects: expect.any(Function),
        }));
});

test('discards the previous clear confirmation when a same-named graph is in the new space', async () => {
    api.manage.clearGraph.mockResolvedValue({status: 200});
    api.manage.getGraphList.mockImplementation(async graphspace => ({
        status: 200,
        data: {records: [{name: 'shared', nickname: graphspace, graphspace}], total: 1},
    }));
    const view = render(<Graph />);
    const openClear = async () => fireEvent.click(within(await screen.findByTestId('graph-card-menu'))
        .getByText('graph.menu.clear_graph'));

    await openClear();
    expect(await screen.findByTestId('clear-confirm-modal')).toBeInTheDocument();
    const oldConfirm = mockClearConfirm;

    mockGraphspace = 'other';
    view.rerender(<Graph />);
    await waitFor(() => expect(screen.getByTestId('graph-card-menu')).toHaveTextContent('other'));
    expect(screen.queryByTestId('clear-confirm-modal')).not.toBeInTheDocument();
    await expect(oldConfirm()).rejects.toThrow('graph.clear_confirm.request_failed');
    expect(api.manage.clearGraph).not.toHaveBeenCalled();

    await openClear();
    fireEvent.click(await screen.findByTestId('clear-confirm-modal'));
    expect(api.manage.clearGraph).toHaveBeenCalledTimes(1);
    expect(api.manage.clearGraph).toHaveBeenCalledWith('other', 'shared', expect.any(Object));
});

test('opens schema clone from the graph card', async () => {
    render(<Graph />);
    const menu = await screen.findByTestId('graph-card-menu');
    fireEvent.click(within(menu).getByText('graph.menu.clone'));
    expect(screen.getByTestId('clone-layer')).toHaveTextContent('default-graph');
});

test('closes the selected editor on a route change even when both spaces have the same graph name', async () => {
    api.manage.getGraphList.mockImplementation(async graphspace => ({
        status: 200,
        data: {records: [{name: 'shared', nickname: graphspace === 'space' ? 'Source alias' : 'Destination alias'}]},
    }));
    const view = render(<Graph />);
    const edit = async () => fireEvent.click(within(await screen.findByTestId('graph-card-menu'))
        .getByText('common.action.edit'));
    await edit();
    expect(screen.getByTestId('edit-layer')).toHaveTextContent('space/shared');

    mockGraphspace = 'other';
    view.rerender(<Graph />);
    expect(screen.queryByTestId('edit-layer')).not.toBeInTheDocument();
    expect(screen.queryByText('Source alias')).not.toBeInTheDocument();

    await waitFor(() => expect(screen.getByText('Destination alias')).toBeInTheDocument());
    await edit();
    expect(screen.getByTestId('edit-layer')).toHaveTextContent('other/shared/Destination alias');
});

test('keeps the selected editor during permission revalidation and closes on confirmed denial', async () => {
    const allowed = mockAuthContext;
    const view = render(<Graph />);
    fireEvent.click(within(await screen.findByTestId('graph-card-menu')).getByText('common.action.edit'));
    const submit = () => screen.getByRole('button', {name: 'submit graph change'});
    expect(submit()).toBeEnabled();

    mockAuthContext = {context: null, loading: true};
    view.rerender(<Graph />);
    expect(screen.getByTestId('edit-layer')).toHaveTextContent('space/default-graph');
    expect(submit()).toBeDisabled();

    mockAuthContext = allowed;
    view.rerender(<Graph />);
    expect(submit()).toBeEnabled();

    mockAuthContext = {context: {role: 'USER', scopes: {}}};
    view.rerender(<Graph />);
    expect(screen.queryByTestId('edit-layer')).not.toBeInTheDocument();
});

test('does not refresh the newly selected space from a completed edit in the old space', async () => {
    const view = render(<Graph />);
    fireEvent.click(within(await screen.findByTestId('graph-card-menu')).getByText('common.action.edit'));
    const oldRefresh = mockEditorRefresh;
    mockGraphspace = 'other';
    view.rerender(<Graph />);
    await waitFor(() => expect(api.manage.getGraphList).toHaveBeenCalledTimes(2));

    await act(async () => oldRefresh());
    expect(api.manage.getGraphList).toHaveBeenCalledTimes(2);
});

test.each([false, true])('refreshes the same readable scope without manage permission (queued %p)', async queued => {
    const view = render(<Graph />);
    fireEvent.click(within(await screen.findByTestId('graph-card-menu')).getByText('common.action.edit'));
    const refresh = mockEditorRefresh;
    if (queued) {
        mockAuthContext = {context: null, loading: true};
        view.rerender(<Graph />);
        await act(async () => refresh());
        expect(api.manage.getGraphList).toHaveBeenCalledTimes(1);
    }

    mockAuthContext = {context: {role: 'USER', actions: {graphspaces: ['read']}, scopes: {}}};
    view.rerender(<Graph />);
    if (!queued) await act(async () => refresh());
    await waitFor(() => expect(api.manage.getGraphList).toHaveBeenCalledTimes(2));
    expect(api.manage.getGraphList.mock.calls[1][0]).toBe('space');
    expect(screen.queryByTestId('edit-layer')).not.toBeInTheDocument();
    expect(within(screen.getByTestId('graph-card-menu')).getByText('common.action.edit')
        .closest('[role="menuitem"]')).toHaveAttribute('aria-disabled', 'true');
});

test.each(['manager', 'reader', 'new identity'])('reports partial creation only in the verified scope (%s)',
    async outcome => {
        mockAuthContext = {...mockAuthContext, identityEpoch: 1};
        const error = jest.spyOn(message, 'error').mockImplementation(() => {});
        try {
            const view = render(<Graph />);
            await screen.findByTestId('graph-card-menu');
            fireEvent.click(screen.getByRole('button', {name: 'graph.create'}));
            const report = mockCreationPartial;
            mockAuthContext = {context: null, loading: true, identityEpoch: 1};
            view.rerender(<Graph />);
            await act(async () => report('graph.form.sample_apply_failed'));
            expect(error).not.toHaveBeenCalled();

            mockAuthContext = {
                context: {role: outcome === 'manager' ? 'SUPERADMIN' : 'USER', scopes: {}},
                identityEpoch: outcome === 'new identity' ? 2 : 1,
            };
            view.rerender(<Graph />);
            if (outcome === 'new identity') {
                expect(error).not.toHaveBeenCalled();
            }
            else {
                expect(error).toHaveBeenCalledTimes(1);
                expect(error).toHaveBeenCalledWith('graph.form.sample_apply_failed');
            }
        }
        finally {
            error.mockRestore();
        }
    });

test('ignores an old space list after the current space shows its graphs', async () => {
    const old = Promise.withResolvers();
    api.manage.getGraphList.mockReturnValueOnce(old.promise).mockResolvedValueOnce({
        status: 200, data: {records: [{name: 'shared', nickname: 'Visible alias', graphspace: 'other'}], total: 1},
    });
    const view = render(<Graph />);
    expect(api.manage.getGraphList).toHaveBeenCalledTimes(1);
    mockGraphspace = 'other';
    view.rerender(<Graph />);
    expect(await screen.findByText('Visible alias')).toBeInTheDocument();
    await act(async () => old.resolve({
        status: 200, data: {records: [{name: 'shared', nickname: 'Late alias', graphspace: 'space'}], total: 12},
    }));
    expect(screen.getByText('Visible alias')).toBeInTheDocument();
    expect(screen.queryByText('Late alias')).not.toBeInTheDocument();
});

test('does not render foreign records in a current graphspace response', async () => {
    api.manage.getGraphList.mockResolvedValue({
        status: 200, data: {records: [
            {name: 'local', nickname: 'Local graph', graphspace: 'space'},
            {name: 'foreign', nickname: 'Foreign graph', graphspace: 'other'},
        ], total: 2},
    });
    render(<Graph />);
    expect(await screen.findByText('Local graph')).toBeInTheDocument();
    expect(screen.queryByText('Foreign graph')).not.toBeInTheDocument();
});

test.each(['space', 'identity'])('hides prior data during a %s change even when the new list fails', async reason => {
    mockAuthContext = {...mockAuthContext, identityEpoch: 1};
    const nextList = Promise.withResolvers();
    const view = render(<Graph />);
    expect(await screen.findByText('Default graph')).toBeInTheDocument();
    api.manage.getGraphList.mockReturnValueOnce(nextList.promise);
    if (reason === 'space') mockGraphspace = 'other';
    else mockAuthContext = {...mockAuthContext, identityEpoch: 2};
    view.rerender(<Graph />);
    expect(screen.queryByText('Default graph')).not.toBeInTheDocument();
    expect(api.manage.getGraphList).toHaveBeenCalledTimes(2);

    await act(async () => nextList.resolve({status: 503}));
    expect(await screen.findByText('graph.unavailable')).toBeInTheDocument();
    expect(screen.queryByText('Default graph')).not.toBeInTheDocument();
});

test.each(['space', 'identity', 'permissions'])('invalidates an unsubmitted delete on %s change', async reason => {
    mockAuthContext = {...mockAuthContext, identityEpoch: 1};
    const destroy = jest.fn();
    const confirm = jest.spyOn(Modal, 'confirm').mockReturnValue({destroy});
    try {
        const view = render(<Graph />);
        fireEvent.click(within(await screen.findByTestId('graph-card-menu')).getByText('common.action.delete'));
        const previousConfirm = confirm.mock.calls[0][0];
        if (reason === 'space') mockGraphspace = 'other';
        else if (reason === 'identity') mockAuthContext = {...mockAuthContext, identityEpoch: 2};
        else mockAuthContext = {context: {role: 'USER', scopes: {}}, identityEpoch: 1};
        view.rerender(<Graph />);
        expect(destroy).toHaveBeenCalledTimes(1);
        await act(async () => previousConfirm.onOk());
        expect(api.manage.delGraph).not.toHaveBeenCalled();
    } finally {
        confirm.mockRestore();
    }
});

test.each([
    ['delGraph', 'common.action.delete'],
    ['loadSampleGraph', 'graph.menu.load_hlm_sample'],
    ['setDefaultGraph', 'graph.menu.set_default'],
    ['clearGraph', 'graph.menu.clear_graph'],
])('refreshes for a reader after an already sent %s succeeds', async (method, menuLabel) => {
    const finished = Promise.withResolvers();
    api.manage[method].mockReturnValue(finished.promise);
    api.manage.getDefaultGraph.mockResolvedValue({status: 200, data: {default_graph: []}});
    api.manage.getGraphList.mockResolvedValueOnce({
        status: 200, data: {records: [{name: 'graph-a', nickname: 'Graph A', graphspace: 'space'}], total: 1},
    }).mockResolvedValueOnce({status: 200, data: {
        records: method === 'delGraph' ? [] : [{name: 'graph-a', nickname: 'Reader graph', graphspace: 'space'}],
        total: method === 'delGraph' ? 0 : 1,
    }});
    recordOlapTask({graphSpace: 'space', graph: 'graph-a', id: -1, algorithm: 'PageRank'});
    const {result: history} = renderHook(() => useOlapTasks('space', 'graph-a'));
    const destroy = jest.fn();
    const confirm = jest.spyOn(Modal, 'confirm').mockReturnValue({destroy});
    const success = jest.spyOn(message, 'success').mockImplementation(() => {});
    const loading = jest.spyOn(message, 'loading').mockReturnValue(jest.fn());
    try {
        const view = render(<Graph />);
        fireEvent.click(within(await screen.findByTestId('graph-card-menu')).getByText(menuLabel));
        let pending;
        if (method === 'clearGraph') {
            fireEvent.click(await screen.findByTestId('clear-confirm-modal'));
        }
        else if (method !== 'setDefaultGraph') {
            await act(async () => {pending = confirm.mock.calls[0][0].onOk();});
        }
        await waitFor(() => expect(api.manage[method]).toHaveBeenCalledTimes(1));
        mockAuthContext = {context: {mode: 'PD', role: 'USER', scopes: {}}};
        view.rerender(<Graph />);
        if (method === 'clearGraph') expect(screen.queryByTestId('clear-confirm-modal')).not.toBeInTheDocument();
        else if (method !== 'setDefaultGraph') expect(destroy).toHaveBeenCalledTimes(1);

        await act(async () => {
            finished.resolve({status: 200, data: {vertices: 1, edges: 0}});
            await pending;
        });
        expect(api.manage.getGraphList).toHaveBeenCalledTimes(2);
        expect(screen.queryByText('Graph A')).not.toBeInTheDocument();
        expect(history.current).toHaveLength(method === 'delGraph' ? 0 : 1);
        expect(success).not.toHaveBeenCalled();
    } finally {
        confirm.mockRestore();
        success.mockRestore();
        loading.mockRestore();
    }
});

test.each([200, 403])('refreshes on settled delete only if the post-denial list permits reading (%i)', async status => {
    const finished = Promise.withResolvers();
    const postDenial = Promise.withResolvers();
    const original = {status: 200, data: {
        records: [{name: 'graph-a', nickname: 'Graph A', graphspace: 'space'}], total: 1,
    }};
    api.manage.delGraph.mockReturnValue(finished.promise);
    api.manage.getGraphList.mockResolvedValueOnce(original).mockReturnValueOnce(postDenial.promise)
        .mockResolvedValueOnce({status: 200, data: {records: [], total: 0}});
    const confirm = jest.spyOn(Modal, 'confirm').mockReturnValue({destroy: jest.fn()});
    const success = jest.spyOn(message, 'success').mockImplementation(() => {});
    const loading = jest.spyOn(message, 'loading').mockReturnValue(jest.fn());
    try {
        const view = render(<Graph />);
        fireEvent.click(within(await screen.findByTestId('graph-card-menu')).getByText('common.action.delete'));
        let pending;
        await act(async () => {pending = confirm.mock.calls[0][0].onOk();});
        mockAuthContext = {context: null, loading: false, error: {status: 403}};
        view.rerender(<Graph />);
        expect(api.manage.getGraphList).toHaveBeenCalledTimes(2);

        await act(async () => {
            finished.resolve({status: 200});
            await pending;
        });
        expect(api.manage.getGraphList).toHaveBeenCalledTimes(2);
        await act(async () => postDenial.resolve(status === 200 ? original : {status}));
        expect(api.manage.getGraphList).toHaveBeenCalledTimes(status === 200 ? 3 : 2);
        expect(screen.queryByText('Graph A')).not.toBeInTheDocument();
        expect(success).not.toHaveBeenCalled();
    } finally {
        confirm.mockRestore();
        success.mockRestore();
        loading.mockRestore();
    }
});

test.each([[200, true], [200, false], [403, true]])(
    'settles a delete after a failed auth refresh when the post-denial list allows it (list %i, queued %p)',
    async (listStatus, queued) => {
        const finished = Promise.withResolvers();
        api.manage.delGraph.mockReturnValue(finished.promise);
        const confirm = jest.spyOn(Modal, 'confirm').mockReturnValue({destroy: jest.fn()});
        const loading = jest.spyOn(message, 'loading').mockReturnValue(jest.fn());
        try {
            const view = render(<Graph />);
            fireEvent.click(within(await screen.findByTestId('graph-card-menu')).getByText('common.action.delete'));
            let pending;
            await act(async () => {pending = confirm.mock.calls[0][0].onOk();});

            if (listStatus === 403) api.manage.getGraphList.mockResolvedValueOnce({status: 403});
            mockAuthContext = {context: null, loading: false, error: {status: 403}};
            await act(async () => view.rerender(<Graph />));
            expect(api.manage.getGraphList).toHaveBeenCalledTimes(2);
            expect(Boolean(screen.queryByText('Default graph'))).toBe(listStatus === 200);

            mockAuthContext = {context: null, loading: true};
            view.rerender(<Graph />);
            const acknowledge = () => act(async () => {
                finished.resolve({status: 200});
                await pending;
            });
            if (queued) await acknowledge();
            expect(api.manage.getGraphList).toHaveBeenCalledTimes(2);

            api.manage.getGraphList.mockResolvedValueOnce({status: 200, data: {records: [], total: 0}});
            mockAuthContext = {context: null, loading: false, error: {status: 503}};
            await act(async () => view.rerender(<Graph />));
            if (!queued) await acknowledge();
            expect(api.manage.getGraphList).toHaveBeenCalledTimes(listStatus === 200 ? 3 : 2);
            expect(screen.queryByText('Default graph')).not.toBeInTheDocument();
        } finally {
            confirm.mockRestore();
            loading.mockRestore();
        }
    }
);

test('blocks a second confirmed delete until the first request settles', async () => {
    const deletion = Promise.withResolvers();
    api.manage.delGraph.mockReturnValue(deletion.promise);
    const confirm = jest.spyOn(Modal, 'confirm').mockReturnValue({destroy: jest.fn()});
    const loading = jest.spyOn(message, 'loading').mockReturnValue(jest.fn());
    const error = jest.spyOn(message, 'error').mockImplementation(() => {});
    try {
        render(<Graph />);
        const button = within(await screen.findByTestId('graph-card-menu')).getByText('common.action.delete');
        fireEvent.click(button);
        fireEvent.click(button);
        const pending = confirm.mock.calls[0][0].onOk();
        await act(async () => confirm.mock.calls[1][0].onOk());
        expect(api.manage.delGraph).toHaveBeenCalledTimes(1);
        expect(error).toHaveBeenCalledWith('graph.delete_confirm.in_progress');
        await act(async () => {
            deletion.resolve({status: 200});
            await pending;
        });
    } finally {
        confirm.mockRestore();
        loading.mockRestore();
        error.mockRestore();
    }
});

test.each([200, 409])('does not notify or reload the new space for a previous delete result %i', async status => {
    const deletion = Promise.withResolvers();
    api.manage.delGraph.mockReturnValue(deletion.promise);
    const dismissLoading = jest.fn();
    const destroy = jest.fn();
    const loading = jest.spyOn(message, 'loading').mockReturnValue(dismissLoading);
    const success = jest.spyOn(message, 'success').mockImplementation(() => {});
    const error = jest.spyOn(message, 'error').mockImplementation(() => {});
    const confirm = jest.spyOn(Modal, 'confirm').mockReturnValue({destroy});
    recordOlapTask({graphSpace: 'space', graph: 'default-graph', id: -1, algorithm: 'PageRank'});
    recordOlapTask({graphSpace: 'other', graph: 'default-graph', id: -2, algorithm: 'PageRank'});
    const {result: previousHistory} = renderHook(() => useOlapTasks('space', 'default-graph'));
    const {result: currentHistory} = renderHook(() => useOlapTasks('other', 'default-graph'));
    try {
        const view = render(<Graph />);
        fireEvent.click(within(await screen.findByTestId('graph-card-menu')).getByText('common.action.delete'));
        const pending = confirm.mock.calls[0][0].onOk();
        const config = api.manage.delGraph.mock.calls[0][2];
        expect(config.signal).toBeUndefined();
        expect(config.shouldHandleResponseEffects()).toBe(true);
        mockGraphspace = 'other';
        view.rerender(<Graph />);
        await waitFor(() => expect(api.manage.getGraphList).toHaveBeenCalledTimes(2));
        expect(config.shouldHandleResponseEffects()).toBe(false);
        expect(dismissLoading).toHaveBeenCalledTimes(1);
        await act(async () => {
            deletion.resolve({status});
            await pending;
        });
        expect(destroy).toHaveBeenCalledTimes(1);
        expect(dismissLoading).toHaveBeenCalledTimes(1);
        expect(success).not.toHaveBeenCalled();
        expect(error).not.toHaveBeenCalled();
        expect(api.manage.getGraphList).toHaveBeenCalledTimes(2);
        expect(previousHistory.current).toHaveLength(status === 200 ? 0 : 1);
        expect(currentHistory.current).toEqual([{id: -2, algorithm: 'PageRank'}]);
    } finally {
        confirm.mockRestore();
        loading.mockRestore();
        success.mockRestore();
        error.mockRestore();
    }
});

test.each([500, 'network'])('reconciles an uncertain delete when reopening its space (%s)', async failure => {
    const deletion = Promise.withResolvers();
    api.manage.delGraph.mockReturnValue(deletion.promise);
    const confirm = jest.spyOn(Modal, 'confirm').mockReturnValue({destroy: jest.fn()});
    const loading = jest.spyOn(message, 'loading').mockReturnValue(jest.fn());
    recordOlapTask({graphSpace: 'space', graph: 'default-graph', id: -1, algorithm: 'PageRank'});
    recordOlapTask({graphSpace: 'other', graph: 'default-graph', id: -2, algorithm: 'WCC'});
    const {result: oldHistory} = renderHook(() => useOlapTasks('space', 'default-graph'));
    const {result: otherHistory} = renderHook(() => useOlapTasks('other', 'default-graph'));
    try {
        const view = render(<Graph />);
        fireEvent.click(within(await screen.findByTestId('graph-card-menu')).getByText('common.action.delete'));
        const pending = confirm.mock.calls[0][0].onOk();
        mockGraphspace = 'other';
        view.rerender(<Graph />);
        await act(async () => {
            if (failure === 'network') deletion.reject(new Error('connection lost'));
            else deletion.resolve({status: failure});
            await pending;
        });
        expect(api.manage.getGraph).not.toHaveBeenCalled();
        expect(oldHistory.current).toHaveLength(1);

        const reopen = async response => {
            api.manage.getGraph.mockResolvedValueOnce(response);
            mockGraphspace = 'space';
            await act(async () => view.rerender(<Graph />));
            expect(api.manage.getGraph).toHaveBeenLastCalledWith('space', 'default-graph', expect.any(Object));
            mockGraphspace = 'other';
            view.rerender(<Graph />);
        };

        await reopen({status: 403});
        expect(oldHistory.current).toHaveLength(1);
        await reopen({status: 404, message: 'GraphSpace does not exist'});
        expect(oldHistory.current).toHaveLength(1);
        await reopen({status: 404, data: {graph_absent: true}});
        expect(api.manage.getGraph).toHaveBeenCalledTimes(3);
        expect(oldHistory.current).toHaveLength(0);
        expect(otherHistory.current).toEqual([{id: -2, algorithm: 'WCC'}]);
    } finally {
        confirm.mockRestore();
        loading.mockRestore();
    }
});

test('invalidates the sent delete response guard before the identity change renders', async () => {
    const deletion = Promise.withResolvers();
    api.manage.delGraph.mockReturnValue(deletion.promise);
    const confirm = jest.spyOn(Modal, 'confirm').mockReturnValue({destroy: jest.fn()});
    const loading = jest.spyOn(message, 'loading').mockReturnValue(jest.fn());
    const success = jest.spyOn(message, 'success').mockImplementation(() => {});
    try {
        render(<Graph />);
        fireEvent.click(within(await screen.findByTestId('graph-card-menu')).getByText('common.action.delete'));
        const pending = confirm.mock.calls[0][0].onOk();
        const config = api.manage.delGraph.mock.calls[0][2];
        expect(config.shouldHandleResponseEffects()).toBe(true);
        window.dispatchEvent(new Event(USER_CHANGE_EVENT));
        expect(config.shouldHandleResponseEffects()).toBe(false);
        await act(async () => {
            deletion.resolve({status: 200});
            await pending;
        });
        expect(success).not.toHaveBeenCalled();
        expect(api.manage.getGraphList).toHaveBeenCalledTimes(1);
    } finally {
        confirm.mockRestore();
        loading.mockRestore();
        success.mockRestore();
    }
});

test.each([
    ['manage', 'Graph has active tasks'],
    ['read', 'graph.delete_confirm.failed'],
    ['identity change', null],
])('reports a pending delete failure only in the verified scope (%s)', async (outcome, expected) => {
    const deletion = Promise.withResolvers();
    const manager = {...mockAuthContext, identityEpoch: 1};
    mockAuthContext = manager;
    api.manage.delGraph.mockReturnValue(deletion.promise);
    api.manage.getGraphList.mockResolvedValue({
        status: 200, data: {records: [{name: 'graph-a', nickname: 'Graph A', graphspace: 'space'}], total: 1},
    });
    const error = jest.spyOn(message, 'error').mockImplementation(() => {});
    const confirm = jest.spyOn(Modal, 'confirm').mockReturnValue({destroy: jest.fn()});
    try {
        const view = render(<Graph />);
        fireEvent.click(within(await screen.findByTestId('graph-card-menu')).getByText('common.action.delete'));
        const pending = confirm.mock.calls[0][0].onOk();
        mockAuthContext = {context: null, loading: true, identityEpoch: 1};
        view.rerender(<Graph />);
        await act(async () => {
            deletion.resolve({status: 409, message: 'Graph has active tasks'});
            await pending;
        });
        expect(error).not.toHaveBeenCalled();
        mockAuthContext = outcome === 'read'
            ? {context: {mode: 'PD', role: 'USER', scopes: {}}, identityEpoch: 1}
            : {...manager, identityEpoch: outcome === 'manage' ? 1 : 2};
        view.rerender(<Graph />);
        if (expected) {
            expect(error).toHaveBeenCalledTimes(1);
            expect(error).toHaveBeenCalledWith(expected);
        }
        else {
            expect(error).not.toHaveBeenCalled();
        }
    } finally {
        confirm.mockRestore();
        error.mockRestore();
    }
});

test.each([
    ['a failed lookup', {status: 503, message: 'private lookup error'}, false],
    ['an array with another default', {status: 200, data: {default_graph: ['graph-a', 'other']}}, true],
    ['an array with only this default', {status: 200, data: {default_graph: ['graph-a']}}, false],
])('shows one safe error for default-graph change after %s', async (_name, lookup, needsConfirmation) => {
    api.manage.getGraphList.mockResolvedValue({
        status: 200, data: {records: [{name: 'graph-a', nickname: 'Graph A', graphspace: 'space'}], total: 1},
    });
    api.manage.getDefaultGraph.mockResolvedValue(lookup);
    api.manage.setDefaultGraph.mockResolvedValue({status: 503, message: 'private write error'});
    const config = {suppressBusinessErrorToast: true, signal: expect.any(AbortSignal), preserveThrottleStatus: true,
        shouldHandleResponseEffects: expect.any(Function)};
    const dismissLoading = jest.fn();
    const loading = jest.spyOn(message, 'loading').mockReturnValue(dismissLoading);
    const error = jest.spyOn(message, 'error').mockImplementation(() => {});
    const confirm = jest.spyOn(Modal, 'confirm').mockReturnValue({destroy: jest.fn()});

    try {
        render(<Graph />);
        const menu = await screen.findByTestId('graph-card-menu');
        await act(async () => fireEvent.click(within(menu).getByText('graph.menu.set_default')));
        expect(api.manage.getDefaultGraph).toHaveBeenCalledWith('space', config);
        if (needsConfirmation) {
            expect(confirm).toHaveBeenCalledTimes(1);
            expect(api.manage.setDefaultGraph).not.toHaveBeenCalled();
            expect(error).not.toHaveBeenCalled();
            await act(async () => confirm.mock.calls[0][0].onOk());
        }
        else {
            expect(confirm).not.toHaveBeenCalled();
        }
        if (lookup.status === 200) {
            expect(api.manage.setDefaultGraph).toHaveBeenCalledTimes(1);
            expect(api.manage.setDefaultGraph).toHaveBeenCalledWith('space', 'graph-a', {
                suppressBusinessErrorToast: true, shouldHandleResponseEffects: expect.any(Function),
                preserveThrottleStatus: true,
            });
            expect(dismissLoading).toHaveBeenCalledTimes(1);
        }
        else {
            expect(api.manage.setDefaultGraph).not.toHaveBeenCalled();
            expect(loading).not.toHaveBeenCalled();
        }
        expect(error.mock.calls).toEqual([['common.msg.operation_failed']]);
    } finally {
        confirm.mockRestore();
        error.mockRestore();
        loading.mockRestore();
    }
});

test.each([
    ['loadSampleGraph', 'graph.menu.load_hlm_sample'],
    ['setDefaultGraph', 'graph.menu.set_default'],
    ['getDefaultGraph', 'graph.menu.set_default'],
])('lets the global throttle warning own the %s response', async (method, menuLabel) => {
    api.manage.getDefaultGraph.mockResolvedValue({status: 200, data: {default_graph: []}});
    api.manage[method].mockResolvedValue({status: 429});
    api.manage.getGraphList.mockResolvedValue({
        status: 200, data: {records: [{name: 'graph-a', nickname: 'Graph A', graphspace: 'space'}], total: 1},
    });
    const confirm = jest.spyOn(Modal, 'confirm').mockReturnValue({destroy: jest.fn()});
    const loading = jest.spyOn(message, 'loading').mockReturnValue(jest.fn());
    const error = jest.spyOn(message, 'error').mockImplementation(() => {});
    try {
        render(<Graph />);
        const menu = await screen.findByTestId('graph-card-menu');
        await act(async () => fireEvent.click(within(menu).getByText(menuLabel)));
        if (method === 'loadSampleGraph') await act(async () => confirm.mock.calls[0][0].onOk());
        expect(api.manage[method]).toHaveBeenCalledTimes(1);
        if (method === 'getDefaultGraph') expect(api.manage.setDefaultGraph).not.toHaveBeenCalled();
        expect(error).not.toHaveBeenCalled();
        expect(api.manage.getGraphList).toHaveBeenCalledTimes(1);
    } finally {
        confirm.mockRestore();
        loading.mockRestore();
        error.mockRestore();
    }
});

test('a late default-graph lookup cannot open a confirmation or write in the new space', async () => {
    const lookup = Promise.withResolvers();
    api.manage.getDefaultGraph.mockReturnValue(lookup.promise);
    api.manage.getGraphList.mockResolvedValue({
        status: 200, data: {records: [{name: 'graph-a', nickname: 'Graph A', graphspace: 'space'}], total: 1},
    });
    const confirm = jest.spyOn(Modal, 'confirm').mockReturnValue({destroy: jest.fn()});
    try {
        const view = render(<Graph />);
        fireEvent.click(within(await screen.findByTestId('graph-card-menu')).getByText('graph.menu.set_default'));
        const signal = api.manage.getDefaultGraph.mock.calls[0][1].signal;
        expect(signal.aborted).toBe(false);
        mockGraphspace = 'other';
        view.rerender(<Graph />);
        await act(async () => lookup.resolve({status: 200, data: {default_graph: 'previous'}}));
        expect(signal.aborted).toBe(true);
        expect(confirm).not.toHaveBeenCalled();
        expect(api.manage.setDefaultGraph).not.toHaveBeenCalled();
    } finally {
        confirm.mockRestore();
    }
});

test.each(['manager', 'reader', 'another identity', 'another space'])(
    'asks the original manager to retry a default lookup completed during revalidation (%s)', async outcome => {
    const lookup = Promise.withResolvers();
    api.manage.getDefaultGraph.mockReturnValue(lookup.promise);
    api.manage.getGraphList.mockResolvedValue({
        status: 200, data: {records: [{name: 'graph-a', nickname: 'Graph A', graphspace: 'space'}], total: 1},
    });
    const manager = {...mockAuthContext, identityEpoch: 1};
    mockAuthContext = manager;
    const notice = jest.spyOn(message, 'error').mockImplementation(() => {});
    try {
        const view = render(<Graph />);
        fireEvent.click(within(await screen.findByTestId('graph-card-menu')).getByText('graph.menu.set_default'));
        const signal = api.manage.getDefaultGraph.mock.calls[0][1].signal;
        mockAuthContext = {context: null, loading: true, identityEpoch: 1};
        view.rerender(<Graph />);
        expect(signal.aborted).toBe(false);
        await act(async () => lookup.resolve({status: 200, data: {default_graph: []}}));
        expect(notice).not.toHaveBeenCalled();

        if (outcome === 'another space') mockGraphspace = 'other';
        mockAuthContext = outcome === 'reader'
            ? {context: {mode: 'PD', role: 'USER', scopes: {}}, identityEpoch: 1}
            : {...manager, identityEpoch: outcome === 'another identity' ? 2 : 1};
        view.rerender(<Graph />);
        expect(notice.mock.calls).toEqual(outcome === 'manager' ? [['graph.set_default.retry_after_recheck']] : []);
        expect(api.manage.setDefaultGraph).not.toHaveBeenCalled();
    } finally {
        notice.mockRestore();
    }
});

test('dismisses a sample confirmation when write permission is lost', async () => {
    const destroy = jest.fn();
    const confirm = jest.spyOn(Modal, 'confirm').mockReturnValue({destroy});
    try {
        const view = render(<Graph />);
        fireEvent.click(within(await screen.findByTestId('graph-card-menu')).getByText('graph.menu.load_hlm_sample'));
        const previousConfirm = confirm.mock.calls[0][0];
        mockAuthContext = {context: {role: 'USER', scopes: {}}};
        view.rerender(<Graph />);
        expect(destroy).toHaveBeenCalledTimes(1);
        await act(async () => previousConfirm.onOk());
        expect(api.manage.loadSampleGraph).not.toHaveBeenCalled();
    } finally {
        confirm.mockRestore();
    }
});

test.each([false, true])('preserves a writable sample through management downgrade (already sent %p)', async sent => {
    const finished = Promise.withResolvers();
    api.manage.loadSampleGraph.mockReturnValue(finished.promise);
    const destroy = jest.fn();
    const update = jest.fn();
    const success = jest.spyOn(message, 'success').mockImplementation(() => {});
    const confirm = jest.spyOn(Modal, 'confirm').mockReturnValue({destroy, update});
    try {
        const view = render(<Graph />);
        fireEvent.click(within(await screen.findByTestId('graph-card-menu')).getByText('graph.menu.load_hlm_sample'));
        const yes = confirm.mock.calls[0][0].onOk;
        let pending;
        if (sent) pending = yes();
        mockAuthContext = {context: null, loading: true};
        view.rerender(<Graph />);
        expect(destroy).not.toHaveBeenCalled();
        expect(update).toHaveBeenLastCalledWith({okButtonProps: {disabled: true}});
        expect(yes()).toBe(false);
        expect(api.manage.loadSampleGraph).toHaveBeenCalledTimes(sent ? 1 : 0);

        mockAuthContext = {context: {role: 'USER', scopes: {write_graphspaces: ['space']}}};
        view.rerender(<Graph />);
        expect(destroy).not.toHaveBeenCalled();
        expect(update).toHaveBeenLastCalledWith({okButtonProps: {disabled: false}});
        if (!sent) pending = yes();
        expect(api.manage.loadSampleGraph).toHaveBeenCalledTimes(1);
        expect(api.manage.loadSampleGraph.mock.calls[0][3].shouldHandleResponseEffects()).toBe(true);
        await act(async () => {
            finished.resolve({status: 200, data: {vertices: 1, edges: 0}});
            await pending;
        });
        await waitFor(() => expect(api.manage.getGraphList).toHaveBeenCalledTimes(2));
        expect(success).toHaveBeenCalledTimes(1);
    } finally {
        confirm.mockRestore();
        success.mockRestore();
    }
});

test.each([false, true])('refreshes a verified reader after a sample succeeds (write %p)', async writable => {
    const finished = Promise.withResolvers();
    api.manage.loadSampleGraph.mockReturnValue(finished.promise);
    const confirm = jest.spyOn(Modal, 'confirm').mockReturnValue({destroy: jest.fn()});
    try {
        const view = render(<Graph />);
        fireEvent.click(within(await screen.findByTestId('graph-card-menu')).getByText('graph.menu.load_hlm_sample'));
        let pending;
        await act(async () => {pending = confirm.mock.calls[0][0].onOk();});
        mockAuthContext = {context: null, loading: true};
        view.rerender(<Graph />);
        await act(async () => {
            finished.resolve({status: 200, data: {vertices: 1, edges: 0}});
            await pending;
        });
        expect(api.manage.getGraphList).toHaveBeenCalledTimes(1);
        mockAuthContext = {context: {role: 'USER', actions: {graphspaces: ['read']},
            scopes: {write_graphspaces: writable ? ['space'] : []}}};
        await act(async () => view.rerender(<Graph />));
        expect(api.manage.getGraphList).toHaveBeenCalledTimes(2);
    } finally {
        confirm.mockRestore();
    }
});

test.each([
    [{status: 401}, true],
    [{status: 403}, true],
    [{status: 503}, false],
    [new Error('connection lost'), false],
])('only evicts the current graph list on an authorization rejection %j', async (failure, evict) => {
    render(<Graph />);
    fireEvent.click(within(await screen.findByTestId('graph-card-menu')).getByText('common.action.edit'));
    expect(screen.getByText('Default graph')).toBeInTheDocument();
    if (failure instanceof Error) api.manage.getGraphList.mockRejectedValueOnce(failure);
    else api.manage.getGraphList.mockResolvedValueOnce(failure);
    await act(async () => mockEditorRefresh());
    expect(await screen.findByText('graph.unavailable')).toBeInTheDocument();
    expect(Boolean(screen.queryByText('Default graph'))).toBe(!evict);
});

test.each([401, 403])('closes an open Schema on a current list %i and permits deliberate reopening', async status => {
    mockAuthContext = {context: null, loading: false, error: {status: 403}};
    render(<Graph />);
    await screen.findByText('Default graph');
    const search = screen.getByRole('button', {name: 'search'});
    await act(async () => fireEvent.click(screen.getByLabelText('common.label.list_mode')));
    const schemaButton = () => screen.getByText('graph.menu.view_schema');
    const dialog = () => screen.queryByTestId('schema-view');
    fireEvent.click(schemaButton());
    expect(dialog()).toHaveTextContent('default-graph');
    const reload = () => act(async () => fireEvent.click(search));

    api.manage.getGraphList.mockResolvedValueOnce({status: 503});
    await reload();
    expect(screen.getByText('graph.unavailable')).toBeInTheDocument();
    expect(dialog()).toBeInTheDocument();

    api.manage.getGraphList.mockResolvedValueOnce({status});
    await reload();
    expect(api.manage.getGraphList.mock.calls.at(-1)[2]).toMatchObject({suppressAuthRevalidation: true});
    expect(screen.queryByText('Default graph')).not.toBeInTheDocument();
    expect(dialog()).not.toBeInTheDocument();

    await act(async () => fireEvent.click(screen.getByRole('button', {name: 'common.action.retry'})));
    expect(dialog()).not.toBeInTheDocument();
    expect(screen.getByText('Default graph')).toBeInTheDocument();
    fireEvent.click(schemaButton());
    expect(dialog()).toHaveTextContent('default-graph');
});

test('ignores an older refresh failure after the same graph list has recovered', async () => {
    const oldRefresh = Promise.withResolvers();
    render(<Graph />);
    fireEvent.click(within(await screen.findByTestId('graph-card-menu')).getByText('common.action.edit'));
    api.manage.getGraphList.mockReturnValueOnce(oldRefresh.promise).mockResolvedValueOnce({
        status: 200, data: {records: [{name: 'default-graph', nickname: 'Saved alias', graphspace: 'space'}], total: 1},
    });

    await act(async () => mockEditorRefresh());
    await act(async () => mockEditorRefresh());
    expect(await screen.findByText('Saved alias')).toBeInTheDocument();
    await act(async () => oldRefresh.reject(new Error('obsolete request failed')));
    expect(screen.queryByText('graph.unavailable')).not.toBeInTheDocument();
    expect(screen.getByText('Saved alias')).toBeInTheDocument();
});

test.each([{status: 403}, {response: {status: 200, data: {status: 401}}}])(
    'invalidates stale graph records and uses the current list authorization after %j', async error => {
        const allowed = {...mockAuthContext, identityEpoch: 1};
        mockAuthContext = allowed;
        const view = render(<Graph />);
        fireEvent.click(within(await screen.findByTestId('graph-card-menu')).getByText('common.action.edit'));
        const obsolete = Promise.withResolvers();
        api.manage.getGraphList.mockReturnValueOnce(obsolete.promise);
        await act(async () => {mockEditorRefresh();});
        const oldSignal = api.manage.getGraphList.mock.calls.at(-1)[2].signal;

        mockAuthContext = {context: null, loading: true, identityEpoch: 1};
        view.rerender(<Graph />);
        expect(screen.getByText('Default graph')).toBeInTheDocument();

        const deniedList = Promise.withResolvers();
        api.manage.getGraphList.mockReturnValueOnce(deniedList.promise);
        mockAuthContext = {...mockAuthContext, error, loading: false};
        view.rerender(<Graph />);
        expect(screen.queryByText('Default graph')).not.toBeInTheDocument();
        expect(oldSignal.aborted).toBe(true);
        expect(api.manage.getGraphList).toHaveBeenCalledTimes(3);
        expect(api.manage.getGraphList.mock.calls[2][2]).toMatchObject({suppressAuthRevalidation: true});
        await act(async () => {
            obsolete.resolve({
                status: 200, data: {records: [{name: 'obsolete', nickname: 'Late graph'}], total: 1},
            });
        });
        expect(screen.queryByText('Late graph')).not.toBeInTheDocument();
        await act(async () => deniedList.resolve({status: 403}));
        expect(screen.getByText('graph.unavailable')).toBeInTheDocument();

        api.manage.getGraphList.mockResolvedValueOnce({
            status: 200, data: {records: [{name: 'reader', nickname: 'Authorized reader graph'}], total: 1},
        });
        await act(async () => fireEvent.click(screen.getByRole('button', {name: 'common.action.retry'})));
        expect(screen.getByText('Authorized reader graph')).toBeInTheDocument();
        expect(within(screen.getByTestId('graph-card-menu')).getByText('common.action.edit')
            .closest('[role="menuitem"]')).toHaveAttribute('aria-disabled', 'true');

        mockAuthContext = {context: null, loading: true, identityEpoch: 1};
        view.rerender(<Graph />);
        expect(api.manage.getGraphList).toHaveBeenCalledTimes(4);
        expect(screen.getByText('Authorized reader graph')).toBeInTheDocument();

        const anotherDeniedList = Promise.withResolvers();
        api.manage.getGraphList.mockReturnValueOnce(anotherDeniedList.promise);
        mockAuthContext = {...mockAuthContext, error: {...error}, loading: false};
        view.rerender(<Graph />);
        expect(api.manage.getGraphList).toHaveBeenCalledTimes(5);
        expect(screen.queryByText('Authorized reader graph')).not.toBeInTheDocument();

        const recovered = Promise.withResolvers();
        api.manage.getGraphList.mockReturnValueOnce(recovered.promise);
        mockAuthContext = allowed;
        view.rerender(<Graph />);
        expect(api.manage.getGraphList).toHaveBeenCalledTimes(6);
        expect(screen.queryByText('Default graph')).not.toBeInTheDocument();
        expect(api.manage.getGraphList.mock.calls[4][2].signal.aborted).toBe(true);
        await act(async () => recovered.resolve({
            status: 200, data: {records: [{name: 'recovered', nickname: 'Fresh graph'}], total: 1},
        }));
        expect(screen.getByText('Fresh graph')).toBeInTheDocument();
        expect(screen.queryByText('graph.unavailable')).not.toBeInTheDocument();
    }
);

test.each([
    {status: 403},
    {data: {status: 401}},
    {response: {status: 403}},
    {response: {status: 200, data: {status: 403}}},
])('keeps a draft after a transport failure but closes it for settled auth rejection %j', async error => {
    const view = render(<Graph />);
    fireEvent.click(within(await screen.findByTestId('graph-card-menu')).getByText('common.action.edit'));
    mockAuthContext = {context: null, loading: false, error: {response: {status: 503}}};
    view.rerender(<Graph />);
    expect(screen.getByTestId('edit-layer')).toBeInTheDocument();
    expect(screen.getByRole('button', {name: 'submit graph change'})).toBeDisabled();

    mockAuthContext = {context: null, loading: false, error};
    view.rerender(<Graph />);
    expect(screen.queryByTestId('edit-layer')).not.toBeInTheDocument();
});

test('coalesces queued and batched edit refreshes without losing a list reload', async () => {
    const allowed = mockAuthContext;
    const view = render(<Graph />);
    fireEvent.click(within(await screen.findByTestId('graph-card-menu')).getByText('common.action.edit'));
    const refresh = mockEditorRefresh;
    mockAuthContext = {context: null, loading: true};
    view.rerender(<Graph />);
    await act(async () => {
        refresh();
        refresh();
    });
    expect(api.manage.getGraphList).toHaveBeenCalledTimes(1);

    mockAuthContext = allowed;
    view.rerender(<Graph />);
    await waitFor(() => expect(api.manage.getGraphList).toHaveBeenCalledTimes(2));
    await act(async () => {
        refresh();
        refresh();
    });
    expect(api.manage.getGraphList).toHaveBeenCalledTimes(3);
});

test.each(['denial', 'identity'])('discards an old queued list refresh after %s', async reason => {
    const allowed = {...mockAuthContext, identityEpoch: 1};
    mockAuthContext = allowed;
    const view = render(<Graph />);
    fireEvent.click(within(await screen.findByTestId('graph-card-menu')).getByText('common.action.edit'));
    const refresh = mockEditorRefresh;
    mockAuthContext = {context: null, loading: true, identityEpoch: 1};
    view.rerender(<Graph />);
    await act(async () => refresh());

    if (reason === 'denial') {
        mockAuthContext = {context: null, loading: false, identityEpoch: 1, error: {status: 403}};
        view.rerender(<Graph />);
        mockAuthContext = allowed;
    }
    else {
        mockAuthContext = {...allowed, identityEpoch: 2};
    }
    await act(async () => view.rerender(<Graph />));
    expect(api.manage.getGraphList).toHaveBeenCalledTimes(reason === 'denial' ? 3 : 2);
});

test('keeps clone disabled when graph creation exists but schema cloning is unsupported', async () => {
    sessionStorage.setItem('hubble_config_', JSON.stringify({pd_enabled: true, graph_create_enabled: true}));
    render(<Graph />);
    const menu = await screen.findByTestId('graph-card-menu');
    expect(within(menu).getByText('graph.menu.clone').closest('[role="menuitem"]'))
        .toHaveAttribute('aria-disabled', 'true');
    fireEvent.click(screen.getByLabelText('common.label.list_mode'));
    const disabledClone = await screen.findByText('graph.menu.clone');
    expect(disabledClone.tagName).toBe('SPAN');
    fireEvent.click(disabledClone);
    expect(screen.queryByTestId('clone-layer')).not.toBeInTheDocument();
});

test('keeps the graph card actions including example datasets', async () => {
    render(<Graph />);

    const menu = await screen.findByTestId('graph-card-menu');
    expect(within(menu).getAllByRole('menuitem')).toHaveLength(8);
    expect(within(menu).getByText('graph.menu.clear_graph')).toBeInTheDocument();
    expect(within(menu).getByText('graph.menu.set_default')).toBeInTheDocument();
    expect(within(menu).getByText('common.action.edit')).toBeInTheDocument();
    expect(within(menu).getByText('graph.menu.load_hlm_sample')).toBeInTheDocument();
    expect(within(menu).getByText('graph.menu.load_rank_sample')).toBeInTheDocument();
    expect(within(menu).getByText('graph.menu.load_loader_sample')).toBeInTheDocument();
    expect(within(menu).getByText('common.action.delete')).toBeInTheDocument();
    expect(within(menu).getByText('graph.menu.clone')).toBeInTheDocument();
});

test('disables graph deletion when the server cannot manage graphs', async () => {
    sessionStorage.setItem('hubble_config_', JSON.stringify({
        pd_enabled: false,
        graph_create_enabled: false,
    }));

    render(<Graph />);

    const menu = await screen.findByTestId('graph-card-menu');
    expect(within(menu).getByText('common.action.delete')
        .closest('[role="menuitem"]')).toHaveAttribute(
        'aria-disabled', 'true'
    );

    fireEvent.click(screen.getByLabelText('common.label.list_mode'));
    await waitFor(() => {
        expect(screen.getAllByText('common.action.delete')
            .some(element => element.tagName === 'SPAN')).toBe(true);
    });
    expect(screen.queryByText('graph.delete_confirm.title'))
        .not.toBeInTheDocument();
});

test('disables example dataset writes for the protected built-in graphspace', async () => {
    mockGraphspace = 'neizhianli';
    api.manage.getGraphList.mockResolvedValue({
        status: 200,
        data: {
            records: [{
                name: 'protected-graph',
                nickname: 'Protected graph',
                graphspace: 'neizhianli',
                default: false,
            }],
            total: 1,
        },
    });

    render(<Graph />);

    const menu = await screen.findByTestId('graph-card-menu');
    [
        'graph.menu.load_hlm_sample',
        'graph.menu.load_rank_sample',
        'graph.menu.load_loader_sample',
    ].forEach(label => {
        expect(within(menu).getByText(label).closest('[role="menuitem"]'))
            .toHaveAttribute('aria-disabled', 'true');
    });
});

test('disables example dataset writes without graphspace update permission', async () => {
    mockAuthContext = {
        context: {
            mode: 'PD',
            role: 'USER',
            scopes: {admin_graphspaces: [], write_graphspaces: []},
        },
    };

    render(<Graph />);

    const menu = await screen.findByTestId('graph-card-menu');
    [
        'graph.menu.load_hlm_sample',
        'graph.menu.load_rank_sample',
        'graph.menu.load_loader_sample',
    ].forEach(label => {
        expect(within(menu).getByText(label).closest('[role="menuitem"]'))
            .toHaveAttribute('aria-disabled', 'true');
    });
    [
        'graph.menu.clear_graph',
        'graph.menu.set_default',
        'common.action.edit',
        'common.action.delete',
    ].forEach(label => {
        expect(within(menu).getByText(label).closest('[role="menuitem"]'))
            .toHaveAttribute('aria-disabled', 'true');
    });
    expect(screen.queryByRole('button', {name: 'graph.create'}))
        .not.toBeInTheDocument();
});

test('separates read-write graph data from GraphSpace management', async () => {
    mockAuthContext = {
        context: {
            mode: 'PD',
            role: 'USER',
            scopes: {admin_graphspaces: [], write_graphspaces: ['space']},
        },
    };
    api.manage.getGraphList.mockResolvedValue({
        status: 200,
        data: {
            records: [{
                name: 'graph-a',
                graphspace: 'space',
                default: false,
            }],
            total: 1,
        },
    });

    render(<Graph />);

    const menu = await screen.findByTestId('graph-card-menu');
    expect(within(menu).getByText('common.action.edit').closest('[role="menuitem"]'))
        .toHaveAttribute('aria-disabled', 'true');
    expect(within(menu).getByText('graph.menu.clear_graph').closest('[role="menuitem"]'))
        .toHaveAttribute('aria-disabled', 'true');
    expect(within(menu).getByText('graph.menu.load_hlm_sample')
        .closest('[role="menuitem"]')).not.toHaveAttribute('aria-disabled');
    expect(screen.queryByRole('button', {name: 'graph.create'}))
        .not.toBeInTheDocument();
});

test('places the new-graph card after existing graphs', async () => {
    render(<Graph />);

    const graphCard = await screen.findByTestId('graph-card-menu');
    const create = screen.getByRole('button', {name: 'graph.create'});

    expect(graphCard.compareDocumentPosition(create)
        & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
});

test('retries a failed graph list without losing the current graphspace', async () => {
    api.manage.getGraphList
        .mockRejectedValueOnce(new Error('down'))
        .mockResolvedValueOnce({
            status: 200,
            data: {
                records: [{
                    name: 'recovered-graph',
                    nickname: 'Recovered graph',
                    graphspace: 'space',
                    default: false,
                }],
                total: 1,
            },
        });

    render(<Graph />);

    expect(await screen.findByText('graph.unavailable')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', {name: 'common.action.retry'}));

    expect(await screen.findByTestId('graph-card-menu')).toBeInTheDocument();
    expect(api.manage.getGraphList).toHaveBeenLastCalledWith(
        'space',
        expect.objectContaining({page_no: 1}),
        {suppressBusinessErrorToast: true, signal: expect.any(AbortSignal),
            shouldHandleResponseEffects: expect.any(Function)}
    );
});

test('explains an empty GraphSpace and distinguishes filtered results', async () => {
    api.manage.getGraphList.mockResolvedValue({
        status: 200,
        data: {records: [], total: 0},
    });
    render(<Graph />);

    expect(await screen.findByText('graph.empty.description')).toBeInTheDocument();
    expect(screen.getByRole('button', {name: 'graph.empty.create'})).toBeInTheDocument();
    expect(screen.getByText('graph.empty.demo_prerequisite')).toBeInTheDocument();
    expect(screen.getByRole('link', {name: 'graph.empty.view_demo'}))
        .toHaveAttribute('href', '/task');

    const search = screen.getByPlaceholderText('graph.search_placeholder');
    fireEvent.change(search, {target: {value: 'missing'}});
    fireEvent.click(screen.getByRole('button', {name: 'search'}));

    expect(await screen.findByText('graph.empty.filtered_description')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', {name: 'graph.empty.clear_filters'}));
    expect(search).toHaveValue('');
});

test('shows a read-only empty state without mutation links', async () => {
    mockAuthContext = {
        context: {
            mode: 'PD',
            role: 'USER',
            scopes: {admin_graphspaces: [], write_graphspaces: []},
        },
    };
    api.manage.getGraphList.mockResolvedValue({
        status: 200,
        data: {records: [], total: 0},
    });

    render(<Graph />);

    expect(await screen.findByText('graph.empty.read_only_description'))
        .toBeInTheDocument();
    expect(screen.queryByRole('button', {name: 'graph.empty.create'}))
        .not.toBeInTheDocument();
    expect(screen.queryByRole('link', {name: 'graph.empty.view_demo'}))
        .not.toBeInTheDocument();
});

test('falls back to the real GraphSpace name in list mode when alias is empty', async () => {
    mockGraphspace = 'space-name';
    api.manage.getGraphList.mockResolvedValue({
        status: 200,
        data: {
            records: [{
                name: 'graph-a',
                nickname: 'Graph A',
                graphspace: 'space-name',
                graphspace_nickname: '',
            }],
            total: 1,
        },
    });
    render(<Graph />);
    await screen.findByTestId('graph-card-menu');

    fireEvent.click(screen.getByLabelText('common.label.list_mode'));

    expect(await screen.findByText('space-name')).toBeInTheDocument();
});

test('keeps the eleven-card image page size fixed without a size selector', async () => {
    api.manage.getGraphList.mockResolvedValue({
        status: 200,
        data: {
            records: [{
                name: 'graph-a',
                nickname: 'Graph A',
                graphspace: 'space',
            }],
            total: 100,
        },
    });
    render(<Graph />);

    await screen.findByTestId('graph-card-menu');
    expect(document.querySelector('.ant-pagination-options-size-changer')).toBeNull();
    expect(api.manage.getGraphList).toHaveBeenLastCalledWith(
        'space',
        expect.objectContaining({page_size: 11}),
        expect.anything()
    );
});
