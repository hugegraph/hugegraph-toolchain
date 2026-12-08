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

import {act, fireEvent, render, screen, waitFor} from '@testing-library/react';
import Graph from './index';
import * as api from '../../api';

let mockAuthContext;

jest.mock('react-i18next', () => ({
    useTranslation: () => ({t: key => key}),
}));

jest.mock('react-router-dom', () => ({
    Link: ({children, to}) => <a href={to}>{children}</a>,
    useNavigate: () => jest.fn(),
    useParams: () => ({graphspace: 'space'}),
}));

jest.mock('../../auth/AuthContext', () => ({
    useAuthContext: () => mockAuthContext,
}));

jest.mock('antd', () => ({
    ...jest.requireActual('antd'),
    Table: ({columns, dataSource, rowKey}) => (
        <table><tbody>{dataSource.map(row => (
            <tr key={row[rowKey]}><td>{columns[0].render(row)}</td></tr>
        ))}</tbody></table>
    ),
}));

jest.mock('../../api', () => ({
    auth: {getVermeer: jest.fn(async () => ({status: 200, data: {enable: false}}))},
    manage: {
        getGraphSpace: jest.fn(),
        getGraphList: jest.fn(),
        getGraph: jest.fn(),
        updateGraph: jest.fn(),
    },
}));

jest.mock('./EditLayer', () => ({CloneLayer: () => null, EditLayer: () => null, ViewLayer: () => null}));
jest.mock('./Card', () => () => <div>graph card</div>);
jest.mock('./ClearGraphConfirmModal', () => () => null);

const installMatchMedia = () => {
    window.matchMedia = jest.fn().mockImplementation(query => ({
        matches: false,
        media: query,
        addListener: jest.fn(),
        removeListener: jest.fn(),
        addEventListener: jest.fn(),
        removeEventListener: jest.fn(),
    }));
};

beforeAll(installMatchMedia);

beforeEach(() => {
    jest.clearAllMocks();
    installMatchMedia();
    sessionStorage.setItem('hubble_config_', JSON.stringify({pd_enabled: true}));
    mockAuthContext = {
        context: {
            mode: 'PD',
            role: 'SPACEADMIN',
            scopes: {all_graphspaces: false, admin_graphspaces: ['space']},
        },
    };
    api.manage.getGraphSpace.mockResolvedValue({
        status: 200,
        data: {name: 'space', nickname: 'Space'},
    });
    api.manage.getGraphList.mockResolvedValue({
        status: 200,
        data: {
            records: [{
                name: 'movie_graph',
                nickname: 'Movie graph',
                graphspace: 'space',
            }],
            total: 1,
        },
    });
});

const openListMode = async () => {
    await screen.findByText('graph card');
    await waitFor(() => expect(document.querySelector('.ant-spin-spinning')).toBeNull());
    await act(async () => {
        fireEvent.click(screen.getByLabelText('common.label.list_mode'));
        await Promise.resolve();
        await api.manage.getGraphList.mock.results[1]?.value;
        await Promise.resolve();
    });
};

const renderGraph = async () => {
    let view;
    await act(async () => {
        view = render(<Graph />);
        await Promise.resolve();
        await Promise.all([
            api.manage.getGraphSpace.mock.results[0]?.value,
            api.manage.getGraphList.mock.results[0]?.value,
        ].filter(Boolean));
        await Promise.resolve();
    });
    return view;
};

test('updates only nickname through the existing PUT contract and uses its server value', async () => {
    api.manage.updateGraph.mockResolvedValue({status: 200});
    api.manage.getGraph.mockResolvedValue({
        status: 200,
        data: {name: 'movie_graph', nickname: 'Movies from server'},
    });
    await renderGraph();
    await openListMode();

    fireEvent.click(screen.getByRole('button', {
        name: 'common.action.edit graph.form.nickname',
    }));
    const input = screen.getByRole('textbox', {name: 'graph.form.nickname'});
    fireEvent.change(input, {target: {value: 'Movies'}});
    fireEvent.keyDown(input, {key: 'Enter'});

    await waitFor(() => expect(api.manage.updateGraph).toHaveBeenCalledWith(
        'space',
        'movie_graph',
        {nickname: 'Movies'},
        {suppressBusinessErrorToast: true, preserveThrottleStatus: true,
            shouldHandleResponseEffects: expect.any(Function)}
    ));
    await waitFor(() => expect(api.manage.getGraph).toHaveBeenCalledWith(
        'space',
        'movie_graph',
        {suppressBusinessErrorToast: true, signal: expect.any(AbortSignal), preserveThrottleStatus: true,
            shouldHandleResponseEffects: expect.any(Function)}
    ));
    expect(await screen.findByText('Movies from server')).toBeInTheDocument();
    expect(screen.getByText('movie_graph')).toBeInTheDocument();
}, 10000);

test('does not expose inline editing outside the server-authorized GraphSpace scope', async () => {
    mockAuthContext = {
        context: {
            mode: 'PD',
            role: 'USER',
            scopes: {all_graphspaces: false, admin_graphspaces: []},
        },
    };
    await renderGraph();
    await openListMode();

    expect(screen.getByText('Movie graph')).toBeInTheDocument();
    expect(screen.queryByRole('button', {
        name: 'common.action.edit graph.form.nickname',
    })).not.toBeInTheDocument();
});

test('does not grant graph administration to a read-write GraphSpace scope', async () => {
    mockAuthContext = {
        context: {
            mode: 'PD',
            role: 'USER',
            scopes: {
                all_graphspaces: false,
                admin_graphspaces: [],
                write_graphspaces: ['space'],
            },
        },
    };
    await renderGraph();
    await openListMode();

    expect(screen.queryByRole('button', {
        name: 'common.action.edit graph.form.nickname',
    })).not.toBeInTheDocument();
});

test.each([
    ['conflicted', {response: {status: 409, data: {message: 'Nickname already exists'}}}, 'Nickname already exists'],
    ['throttled', null, null],
])('keeps a %s PUT draft visible', async (_failure, rejection, notice) => {
    if (rejection) {
        api.manage.updateGraph.mockRejectedValue(rejection);
    }
    else {
        api.manage.updateGraph.mockResolvedValue({status: 429});
    }
    await renderGraph();
    await openListMode();

    fireEvent.click(screen.getByRole('button', {
        name: 'common.action.edit graph.form.nickname',
    }));
    const input = screen.getByRole('textbox', {name: 'graph.form.nickname'});
    fireEvent.change(input, {target: {value: 'Keep draft'}});
    fireEvent.click(screen.getByRole('button', {name: 'common.action.save'}));

    await waitFor(() => expect(screen.getByRole('button', {name: 'common.action.save'})).toBeEnabled());
    if (notice) {
        expect(screen.getByText(notice)).toHaveAttribute('role', 'alert');
        expect(screen.getAllByText(notice)).toHaveLength(1);
    }
    else {
        expect(screen.queryByText('common.msg.operation_failed')).not.toBeInTheDocument();
    }
    expect(screen.getByRole('textbox', {name: 'graph.form.nickname'}))
        .toHaveValue('Keep draft');
    expect(screen.getByRole('button', {name: 'common.action.save'})).toBeEnabled();
    expect(api.manage.getGraph).not.toHaveBeenCalled();
    expect(api.manage.updateGraph).toHaveBeenCalledWith(
        'space',
        'movie_graph',
        {nickname: 'Keep draft'},
        {suppressBusinessErrorToast: true, preserveThrottleStatus: true,
            shouldHandleResponseEffects: expect.any(Function)}
    );
    fireEvent.click(screen.getByRole('button', {name: 'common.action.cancel'}));
    expect(screen.getByText('Movie graph')).toBeInTheDocument();
}, 10000);

test.each([503, 429])('cancels to the refreshed nickname after an accepted PUT and detail status %s', async status => {
    api.manage.updateGraph.mockResolvedValue({status: 200});
    api.manage.getGraph.mockResolvedValue({status});
    await renderGraph();
    await openListMode();
    const refreshed = Promise.withResolvers();
    api.manage.getGraphList.mockReturnValueOnce(refreshed.promise);
    const editButton = () => screen.getByRole('button', {name: 'common.action.edit graph.form.nickname'});

    fireEvent.click(editButton());
    const input = screen.getByRole('textbox', {name: 'graph.form.nickname'});
    fireEvent.change(input, {target: {value: 'Movies'}});
    fireEvent.click(screen.getByRole('button', {name: 'common.action.save'}));

    await waitFor(() => expect(screen.getByRole('button', {name: 'common.action.save'})).toBeEnabled());
    if (status === 429) {
        expect(screen.queryByText('common.msg.operation_failed')).not.toBeInTheDocument();
    }
    else {
        expect(screen.getByText('common.msg.operation_failed')).toHaveAttribute('role', 'alert');
    }
    expect(api.manage.getGraphList.mock.results.at(-1).value).toBe(refreshed.promise);
    await act(async () => refreshed.resolve({
        status: 200,
        data: {records: [{name: 'movie_graph', nickname: 'Movies from server', graphspace: 'space'}], total: 1},
    }));
    expect(input).toHaveValue('Movies');

    fireEvent.keyDown(input, {key: 'Escape'});
    expect(screen.getByText('Movies from server')).toBeInTheDocument();
    fireEvent.click(editButton());
    expect(screen.getByRole('textbox', {name: 'graph.form.nickname'})).toHaveValue('Movies from server');
    expect(api.manage.updateGraph).toHaveBeenCalledTimes(1);
}, 10000);

test('preserves the nickname draft and inline error while rechecking permissions', async () => {
    api.manage.updateGraph.mockRejectedValueOnce({response: {
        status: 403, data: {status: 403, message: 'Please retry'},
    }});
    const allowed = mockAuthContext;
    const view = await renderGraph();
    await openListMode();
    fireEvent.click(screen.getByRole('button', {name: 'common.action.edit graph.form.nickname'}));
    const alias = () => screen.getByRole('textbox', {name: 'graph.form.nickname'});
    const save = () => screen.getByRole('button', {name: 'common.action.save'});
    fireEvent.change(alias(), {target: {value: 'Unsaved nickname'}});
    fireEvent.click(save());
    expect(await screen.findByText('Please retry')).toHaveAttribute('role', 'alert');

    mockAuthContext = {context: null, loading: true};
    view.rerender(<Graph />);
    expect(alias()).toHaveValue('Unsaved nickname');
    expect(screen.getByText('Please retry')).toHaveAttribute('role', 'alert');
    expect(save()).toBeDisabled();
    fireEvent.keyDown(alias(), {key: 'Enter'});
    expect(api.manage.updateGraph).toHaveBeenCalledTimes(1);

    mockAuthContext = allowed;
    view.rerender(<Graph />);
    expect(alias()).toHaveValue('Unsaved nickname');
    expect(save()).toBeEnabled();
    mockAuthContext = {context: {role: 'USER', mode: 'PD', scopes: {}}};
    view.rerender(<Graph />);
    expect(screen.queryByRole('textbox', {name: 'graph.form.nickname'})).not.toBeInTheDocument();
    expect(screen.queryByText('Please retry')).not.toBeInTheDocument();
    mockAuthContext = allowed;
    view.rerender(<Graph />);
    fireEvent.click(screen.getByRole('button', {name: 'common.action.edit graph.form.nickname'}));
    expect(alias()).toHaveValue('Movie graph');
}, 10000);

test('finishes an accepted nickname change through a permission recheck', async () => {
    const detail = Promise.withResolvers();
    api.manage.updateGraph.mockResolvedValue({status: 200});
    api.manage.getGraph.mockReturnValue(detail.promise);
    const allowed = mockAuthContext;
    const view = await renderGraph();
    await openListMode();
    fireEvent.click(screen.getByRole('button', {name: 'common.action.edit graph.form.nickname'}));
    const alias = screen.getByRole('textbox', {name: 'graph.form.nickname'});
    fireEvent.change(alias, {target: {value: 'Saved nickname'}});
    fireEvent.keyDown(alias, {key: 'Enter'});
    await waitFor(() => expect(api.manage.getGraph).toHaveBeenCalledTimes(1));
    const {signal} = api.manage.getGraph.mock.calls[0][2];

    mockAuthContext = {context: null, loading: true};
    view.rerender(<Graph />);
    expect(signal.aborted).toBe(false);
    await act(async () => detail.resolve({
        status: 200, data: {name: 'movie_graph', nickname: 'Nickname from server'},
    }));
    mockAuthContext = allowed;
    view.rerender(<Graph />);
    expect(screen.getByText('Nickname from server')).toBeInTheDocument();
    expect(api.manage.updateGraph).toHaveBeenCalledTimes(1);
}, 10000);

test.each(['reader downgrade', 'auth-context denial'])('refreshes after a dispatched nickname PUT and %s', async loss => {
    const write = Promise.withResolvers();
    api.manage.updateGraph.mockImplementation((_space, _graph, _body, {signal}) => {
        signal?.addEventListener('abort', () => write.reject(new Error('Request canceled')), {once: true});
        return write.promise;
    });
    const view = await renderGraph();
    await openListMode();
    const edit = () => screen.queryByRole('button', {name: 'common.action.edit graph.form.nickname'});
    fireEvent.click(edit());
    const alias = screen.getByRole('textbox', {name: 'graph.form.nickname'});
    fireEvent.change(alias, {target: {value: 'Saved nickname'}});
    fireEvent.keyDown(alias, {key: 'Enter'});
    await waitFor(() => expect(api.manage.updateGraph).toHaveBeenCalledTimes(1));
    const config = api.manage.updateGraph.mock.calls[0][3];
    expect(config.shouldHandleResponseEffects()).toBe(true);

    const denied = loss === 'auth-context denial';
    const reads = api.manage.getGraphList.mock.calls.length + (denied ? 1 : 0);
    mockAuthContext = denied
        ? {context: null, error: {status: 403}}
        : {context: {mode: 'PD', role: 'USER', scopes: {}}};
    view.rerender(<Graph />);
    expect(edit()).not.toBeInTheDocument();
    expect(await screen.findByText('Movie graph')).toBeInTheDocument();
    expect(config.shouldHandleResponseEffects()).toBe(false);
    expect(api.manage.getGraphList).toHaveBeenCalledTimes(reads);

    api.manage.getGraphList.mockResolvedValue({
        status: 200,
        data: {records: [{name: 'movie_graph', nickname: 'Saved nickname', graphspace: 'space'}], total: 1},
    });
    await act(async () => write.resolve({status: 200}));

    expect(api.manage.getGraphList).toHaveBeenCalledTimes(reads + 1);
    expect(screen.getByText('Saved nickname')).toBeInTheDocument();
    expect(api.manage.getGraph).not.toHaveBeenCalled();
}, 10000);

test.each([false, true])('reloads an accepted nickname only in the same reader scope (identity change %p)',
    async switched => {
        const detail = Promise.withResolvers();
        const nickname = 'Nickname from server';
        const allowed = {...mockAuthContext, identityEpoch: 1};
        mockAuthContext = allowed;
        api.manage.updateGraph.mockResolvedValue({status: 200});
        api.manage.getGraph.mockReturnValue(detail.promise);
        const view = await renderGraph();
        await openListMode();
        fireEvent.click(screen.getByRole('button', {name: 'common.action.edit graph.form.nickname'}));
        const alias = screen.getByRole('textbox', {name: 'graph.form.nickname'});
        fireEvent.change(alias, {target: {value: 'Saved nickname'}});
        fireEvent.keyDown(alias, {key: 'Enter'});
        await waitFor(() => expect(api.manage.getGraph).toHaveBeenCalledTimes(1));
        const {signal} = api.manage.getGraph.mock.calls[0][2];
        mockAuthContext = {context: null, loading: true, identityEpoch: 1};
        view.rerender(<Graph />);
        expect(signal.aborted).toBe(false);

        api.manage.getGraphList.mockResolvedValue({
            status: 200, data: {records: [{name: 'movie_graph', nickname, graphspace: 'space'}], total: 1},
        });
        mockAuthContext = {
            context: {mode: 'PD', role: 'USER', scopes: {}},
            identityEpoch: switched ? 2 : 1,
        };
        view.rerender(<Graph />);
        expect(signal.aborted).toBe(true);
        const reads = api.manage.getGraphList.mock.calls.length;
        await act(async () => detail.reject(new Error('Request aborted')));

        expect(api.manage.getGraphList).toHaveBeenCalledTimes(reads + (switched ? 0 : 1));
        expect(screen.getByText(nickname)).toBeInTheDocument();
        expect(screen.queryByRole('button', {name: 'common.action.edit graph.form.nickname'}))
            .not.toBeInTheDocument();
    }, 10000);
