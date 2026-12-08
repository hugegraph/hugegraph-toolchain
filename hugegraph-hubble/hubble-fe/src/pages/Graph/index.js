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

import PageHeader from '../../components/PageHeader';
import {
    Table,
    Space,
    Row,
    Col,
    Button,
    Input,
    Radio,
    DatePicker,
    Card,
    Modal,
    message,
    Pagination,
    Spin,
    Alert,
    Tooltip,
    Empty,
} from 'antd';
import {useState, useEffect, useCallback, useLayoutEffect, useMemo, useRef} from 'react';
import {useTranslation} from 'react-i18next';
import {CloneLayer, EditLayer, ViewLayer} from './EditLayer';
import {PlusOutlined} from '@ant-design/icons';
import {Link, useParams, useNavigate} from 'react-router-dom';
import style from './index.module.scss';
import * as api from '../../api';
import {isGraphCreateEnabled, isPdEnabled, isSchemaCloneEnabled} from '../../utils/config';
import {
    DEFAULT_GRAPHSPACE,
    isGraphDefaultMutationEnabled,
} from '../../utils/productMode';
import dayjs from 'dayjs';
import GraphCard from './Card';
import ClearGraphConfirmModal from './ClearGraphConfirmModal';
import KeyboardAction from '../../components/KeyboardAction';
import {getResourceDisplayName} from '../../utils/displayName';
import {sanitizePublicError} from '../../utils/publicError';
import EditableNicknameCell from './EditableNicknameCell';
import {TopbarPageContextSlot} from '../../components/Topbar/PageContextSlot';
import {useAuthContext} from '../../auth/AuthContext';
import {useGraphspaceAccess} from '../../auth/graphspaceAccess';
import {captureOlapTaskCleanup, getDeferredOlapTaskCleanups} from '../../modules/algorithm/olapTaskRegistry';
import {getUserChangeVersion} from '../../utils/user';

const matchesGraphScope = (selection, graphspace, identityEpoch) => (
    selection && selection.graphspace === graphspace && selection.identityEpoch === identityEpoch
);

const isAuthRejected = error => [
    error?.status, error?.data?.status, error?.response?.status, error?.response?.data?.status,
].some(status => [401, 403].includes(Number(status)));

const isGraphOperationCurrent = operation => (
    !operation.signal.aborted && operation.userChangeVersion === getUserChangeVersion()
);

const canSubmitGraphOperation = operation => operation?.canSubmit === true && isGraphOperationCurrent(operation);

const scopedConfirmation = (operation, options) => {
    const dismiss = () => modal?.destroy?.();
    const modal = Modal.confirm({
        ...options,
        onOk: () => operation.dismissals.has(dismiss) && canSubmitGraphOperation(operation)
            && options.onOk(),
        afterClose: () => {
            operation.dismissals.delete(dismiss);
            operation.confirmations.delete(modal);
        },
    });
    operation.dismissals.add(dismiss);
    operation.confirmations.add(modal);
};

const scopedLoading = (operation, text) => {
    const hide = message.loading(text, 0);
    operation.dismissals.add(hide);
    return () => {
        if (operation.dismissals.delete(hide)) hide();
    };
};

const scopedRequestConfig = operation => ({
    signal: operation.signal,
    suppressBusinessErrorToast: true,
    shouldHandleResponseEffects: () => isGraphOperationCurrent(operation),
});

// Permission and route changes cancel reads and dialogs. A sent write still needs its result.
const graphWriteConfig = operation => ({
    suppressBusinessErrorToast: true,
    shouldHandleResponseEffects: () => isGraphOperationCurrent(operation),
    preserveThrottleStatus: true,
});

const disposeGraphOperation = operation => {
    if (!operation) return;
    operation.controller.abort();
    for (const dismiss of operation.dismissals) dismiss();
    operation.dismissals.clear();
    operation.confirmations.clear();
};

const useGraphOperation = (scope, permitted, checking = false) => {
    const current = useRef(null);
    useLayoutEffect(() => {
        if (current.current?.scope !== scope || (!checking && !permitted)) {
            disposeGraphOperation(current.current);
            current.current = null;
        }
        if (permitted && !current.current) {
            const controller = new AbortController();
            current.current = {scope, controller, signal: controller.signal, userChangeVersion: getUserChangeVersion(),
                dismissals: new Set(),
                confirmations: new Set()};
        }
        const operation = current.current;
        if (operation) {
            operation.canSubmit = permitted;
            for (const modal of operation.confirmations) modal?.update?.({okButtonProps: {disabled: !permitted}});
        }
    }, [scope, permitted, checking]);
    useLayoutEffect(() => () => {
        disposeGraphOperation(current.current);
        current.current = null;
    }, []);
    return current;
};

const GraphRowAction = ({onAction, graph, children}) => {
    const handleClick = useCallback(() => onAction(graph), [graph, onAction]);

    return <Button type='link' onClick={handleClick}>{children}</Button>;
};

const GraphNicknameColumn = ({canEdit, checking, onSave, row, t}) => {
    const handleSave = useCallback(nickname => onSave(row, nickname), [onSave, row]);
    const renderValue = useCallback(displayName => (
        <Link to={`/gremlin/${row.graphspace || 'DEFAULT'}/${row.name}`}>
            {displayName}
            {row.default && (
                <span className={style.default}>
                    {t('common.label.default')}
                </span>
            )}
        </Link>
    ), [row, t]);

    return (
        <EditableNicknameCell
            key={String(canEdit || checking)}
            canEdit={canEdit}
            name={row.name}
            nickname={row.nickname}
            onSave={handleSave}
            renderValue={renderValue}
        />
    );
};

const Graph = () => {
    const {t} = useTranslation();
    const [list, setList] = useState(null);
    const [lastAuthDenial, setLastAuthDenial] = useState(null);
    const [dateData, setDateData] = useState('');
    const [graphname, setGraphname] = useState('');
    const [searchText, setSearchText] = useState('');
    const [graphEditor, setGraphEditor] = useState(null);
    const [viewSelection, setViewSelection] = useState(null);
    const [listType, setListType] = useState('image');
    const [listRevision, setListRevision] = useState(0);
    const [pagination, setPagination] = useState({current: 1, pageSize: 11});
    const {current: page, pageSize} = pagination;
    const [clearSelection, setClearSelection] = useState(null);
    const [pendingSample, setPendingSample] = useState(null);
    const {graphspace} = useParams();
    const navigate = useNavigate();
    const pdMode = isPdEnabled();
    const graphCreateEnabled = isGraphCreateEnabled();
    const schemaCloneEnabled = isSchemaCloneEnabled();
    const graphCreateUnavailableHint = t('graph.server_upgrade_hint');
    const cloneUnavailableHint = t('graph.clone.unavailable');
    const graphDefaultMutationEnabled = isGraphDefaultMutationEnabled(pdMode);
    const {canManage, canWrite} = useGraphspaceAccess(graphspace);
    const {context: authContext, error: authError, loading: authLoading, identityEpoch} = useAuthContext();
    const userChangeVersion = getUserChangeVersion();
    const graphAccessRejected = !authContext && !authLoading && isAuthRejected(authError);
    // Invalidate old reads on each denial. The graph list endpoint makes its own access decision.
    const authDenial = graphAccessRejected ? authError
        : (!authContext && lastAuthDenial && lastAuthDenial.identityEpoch === identityEpoch
            ? lastAuthDenial.error : null);
    const listScope = useMemo(() => ({graphspace, identityEpoch, authDenial}), [graphspace, identityEpoch, authDenial]);
    const visibleList = list?.scope === listScope ? list : null;
    const data = visibleList?.records ?? [];
    const totalGraphs = visibleList?.total ?? 0;
    const loading = visibleList?.loading ?? true;
    const listUnavailable = visibleList?.unavailable ?? false;
    const visibleView = viewSelection?.scope === listScope ? viewSelection : null;
    const graphAccessPending = !authContext && !graphAccessRejected;
    const operationRef = useGraphOperation(listScope, canManage, graphAccessPending);
    const sampleOperationRef = useGraphOperation(listScope, canWrite, graphAccessPending);
    const visibleClear = (graphAccessPending || canManage) && clearSelection?.scope === listScope
        ? clearSelection : null;
    const sampleLoading = pendingSample?.scope === listScope && !pendingSample.signal.aborted ? pendingSample.key : '';
    // The graph list endpoint applies the current reader's Server-side authorization.
    const canRefreshGraphs = Boolean(authContext);
    const canRefreshAfterWrite = canRefreshGraphs || visibleList?.readable === true;
    const awaitingGraphRead = authLoading || (graphAccessPending && !canRefreshAfterWrite)
        || (graphAccessRejected && loading);
    const activeEditor = (graphAccessPending || canManage) &&
        matchesGraphScope(graphEditor, graphspace, identityEpoch) ? graphEditor : null;
    const currentGraphAccess = useRef(null);
    const pendingGraphRefresh = useRef(null);
    const pendingGraphErrors = useRef([]);
    const [vermeerEnabled, setVermeerEnabled] = useState(false);
    const canUseGraphCompute = authContext?.role === 'SUPERADMIN' || authContext?.mode === 'NON_AUTH';
    useEffect(() => {
        let active = true;
        setVermeerEnabled(false);
        if (canUseGraphCompute) {
            api.auth.getVermeer({suppressBusinessErrorToast: true}).then(response => {
                if (active) setVermeerEnabled(response?.status === 200 && response.data?.statistics_available === true);
            }).catch(() => {});
        }
        return () => { active = false; };
    }, [canUseGraphCompute, identityEpoch]);

    useEffect(() => {
        if (graphEditor && !activeEditor) {
            setGraphEditor(null);
        }
    }, [activeEditor, graphEditor]);

    useEffect(() => {
        if (clearSelection && !visibleClear) {
            setClearSelection(null);
        }
    }, [clearSelection, visibleClear]);

    const handleRefresh = useCallback(() => {
        setListRevision(value => value + 1);
    }, []);

    useLayoutEffect(() => {
        if (graphAccessRejected) {
            setLastAuthDenial({identityEpoch, error: authError});
            setViewSelection(null);
        }
        else if (canRefreshGraphs) {
            setLastAuthDenial(null);
        }
    }, [authError, canRefreshGraphs, graphAccessRejected, identityEpoch]);

    useLayoutEffect(() => {
        currentGraphAccess.current = {
            activeEditor, canManage, canRefreshGraphs, canRefreshAfterWrite, awaitingGraphRead, graphAccessPending,
            graphspace, identityEpoch, listScope,
        };
        const pending = pendingGraphRefresh.current;
        if (pending) {
            const sameScope = matchesGraphScope(pending, graphspace, identityEpoch);
            if (!sameScope || !awaitingGraphRead) {
                pendingGraphRefresh.current = null;
                if (sameScope && canRefreshAfterWrite && pending.listScope === listScope) handleRefresh();
            }
        }
        const errors = pendingGraphErrors.current.filter(error => error.scope === listScope);
        pendingGraphErrors.current = graphAccessPending ? errors : [];
        if (canRefreshGraphs) {
            for (const {canShowDetail, detail, fallback} of errors) {
                const notice = canShowDetail?.() ? detail : fallback;
                if (notice) message.error(notice);
            }
        }
        return () => { currentGraphAccess.current = null; };
    }, [activeEditor, awaitingGraphRead, canManage, canRefreshAfterWrite, canRefreshGraphs, graphAccessPending,
        graphspace, handleRefresh, identityEpoch, listScope]);

    const refreshEditedGraphs = useCallback(() => {
        const access = currentGraphAccess.current;
        if (getUserChangeVersion() !== userChangeVersion || !matchesGraphScope(access, graphspace, identityEpoch)) {
            return;
        }
        if (access.awaitingGraphRead) {
            pendingGraphRefresh.current = {graphspace, identityEpoch, listScope: access.listScope};
        }
        else if (access.canRefreshAfterWrite) {
            handleRefresh();
        }
    }, [graphspace, handleRefresh, identityEpoch, userChangeVersion]);

    const reportGraphError = useCallback((operation, detail, fallback = detail) => {
        const access = currentGraphAccess.current;
        if (!isGraphOperationCurrent(operation) || access?.listScope !== operation.scope) return;
        if (access.graphAccessPending) {
            pendingGraphErrors.current.push({
                scope: operation.scope, detail, fallback, canShowDetail: () => isGraphOperationCurrent(operation),
            });
        }
        else if (operation.canSubmit) {
            message.error(detail);
        }
    }, []);

    const reportCreationPartial = useCallback(noticeKey => {
        const access = currentGraphAccess.current;
        if (getUserChangeVersion() !== userChangeVersion || access?.listScope !== listScope) return;
        const fallback = t(noticeKey);
        if (access.graphAccessPending) {
            pendingGraphErrors.current.push({scope: listScope, fallback});
        }
        else if (access.canRefreshGraphs) {
            message.error(fallback);
        }
    }, [listScope, t, userChangeVersion]);

    const handlePagination = useCallback(current => {
        setPagination({...pagination, current});
    }, [pagination]);

    const handleTable = useCallback(pagination => {
        setPagination(pagination);
    }, []);

    const handleListType = useCallback(e => {
        setListType(e.target.value);
        setPagination({...pagination, current: 1, pageSize: e.target.value === 'image' ? 11 : 10});
    }, [pagination]);

    const handleSearch = useCallback(val => {
        setGraphname(val);
        handleRefresh();
    }, [handleRefresh]);

    const handleSearchTextChange = useCallback(event => {
        setSearchText(event.target.value);
    }, []);

    const handleClearFilters = useCallback(() => {
        setDateData('');
        setGraphname('');
        setSearchText('');
        setPagination(value => ({...value, current: 1}));
        handleRefresh();
    }, [handleRefresh]);

    const openGraphEditor = useCallback((kind, item) => {
        if (!canManage || (item && item.graphspace !== graphspace)) {
            return;
        }
        setGraphEditor({kind, graphspace, identityEpoch, graph: item?.name, nickname: item?.nickname});
    }, [canManage, graphspace, identityEpoch]);

    const showEditLayer = useCallback(() => openGraphEditor('edit'), [openGraphEditor]);

    const showClone = useCallback(item => openGraphEditor('clone', item), [openGraphEditor]);

    const clearGraph = useCallback(graph => {
        const operation = operationRef.current;
        if (!canSubmitGraphOperation(operation) || operation.scope !== listScope) return;
        setClearSelection({graph, scope: listScope});
    }, [listScope, operationRef]);

    const handleClearSuccess = useCallback(() => {
        const operation = operationRef.current;
        if (!visibleClear || operation?.scope !== visibleClear.scope) return;
        if (canSubmitGraphOperation(operation)) message.success(t('common.msg.success'));
        setClearSelection(null);
    }, [operationRef, t, visibleClear]);

    const handleClearCancel = useCallback(() => {
        setClearSelection(null);
    }, []);

    const handleClearConfirm = useCallback(async () => {
        const operation = operationRef.current;
        if (!canSubmitGraphOperation(operation) || !visibleClear || operation.scope !== visibleClear.scope) {
            return Promise.reject(new Error(t('graph.clear_confirm.request_failed')));
        }
        const response = await api.manage.clearGraph(graphspace, visibleClear.graph, graphWriteConfig(operation));
        if (response == null || response.status === 200) refreshEditedGraphs();
        return response;
    }, [graphspace, operationRef, refreshEditedGraphs, t, visibleClear]);

    const loadSample = useCallback((graph, dataset) => {
        const operation = sampleOperationRef.current;
        if (!canSubmitGraphOperation(operation) || operation.scope !== listScope) return;
        scopedConfirmation(operation, {
            title: t(`graph.sample.${dataset}_title`),
            content: t(`graph.sample.${dataset}_description`, {graph}),
            okText: t('graph.sample.confirm'),
            cancelText: t('common.action.cancel'),
            onOk: async () => {
                const pending = {scope: listScope, signal: operation.signal, key: `${graph}:${dataset}`};
                setPendingSample(pending);
                try {
                    const res = await api.manage.loadSampleGraph(
                        graphspace,
                        graph,
                        dataset,
                        graphWriteConfig(operation)
                    );
                    if (res?.status === 429) return;
                    if (res?.status !== 200) {
                        throw new Error(res?.message || t('graph.sample.failed'));
                    }
                    if (canSubmitGraphOperation(operation)) {
                        message.success(t('graph.sample.success', {vertices: res.data.vertices, edges: res.data.edges}));
                    }
                    refreshEditedGraphs();
                }
                catch (error) {
                    const fallback = t('graph.sample.failed');
                    reportGraphError(operation, sanitizePublicError(error?.message, fallback), fallback);
                }
                finally {
                    setPendingSample(current => current === pending ? null : current);
                }
            },
        });
    }, [graphspace, listScope, refreshEditedGraphs, reportGraphError, sampleOperationRef, t]);

    const showSchema = useCallback(graph => {
        setViewSelection({graph, scope: listScope});
    }, [listScope]);

    const deleteGraph = useCallback(graph => {
        const operation = operationRef.current;
        if (!canSubmitGraphOperation(operation) || operation.scope !== listScope) return;
        scopedConfirmation(operation, {
            title: t('graph.delete_confirm.title'),
            content: t('graph.delete_confirm.irreversible'),
            onOk: async () => {
                const cleanup = captureOlapTaskCleanup(graphspace, graph);
                if (!cleanup.start()) {
                    reportGraphError(operation, t('graph.delete_confirm.in_progress'));
                    return;
                }
                const hide = scopedLoading(operation, t('graph.delete_confirm.deleting'));
                const showFailure = (failure, status = failure?.status) => {
                    if (status === 429) {
                        cleanup.discard();
                        return;
                    }
                    if (!(status >= 400 && status < 500)) {
                        cleanup.defer();
                        refreshEditedGraphs();
                        reportGraphError(operation, t('graph.delete_confirm.unconfirmed'));
                        return;
                    }
                    cleanup.discard();
                    const fallback = t('graph.delete_confirm.failed');
                    const detail = sanitizePublicError(failure?.message, fallback);
                    reportGraphError(operation, detail, fallback);
                };
                try {
                    const res = await api.manage.delGraph(graphspace, graph, graphWriteConfig(operation));
                    if (res?.status === 200) {
                        cleanup.confirm();
                        if (canSubmitGraphOperation(operation)) {
                            message.success(t('graph.delete_confirm.success'));
                        }
                        refreshEditedGraphs();
                        return;
                    }

                    showFailure(res);
                }
                catch (error) {
                    const response = error?.response ?? error;
                    showFailure(response?.data, response?.data?.status ?? response?.status);
                }
                finally {
                    hide();
                }
            },
        });
    }, [graphspace, listScope, operationRef, refreshEditedGraphs, reportGraphError, t]);

    const setDefault = useCallback((graph, operation) => {
        if (!canSubmitGraphOperation(operation)) return;
        const hide = scopedLoading(operation, t('graph.set_default.setting'));
        return api.manage.setDefaultGraph(graphspace, graph, graphWriteConfig(operation)).then(res => {
            if (res?.status === 429) return;
            if (res?.status === 200) {
                if (canSubmitGraphOperation(operation)) message.success(t('graph.set_default.success'));
                refreshEditedGraphs();
                return;
            }
            reportGraphError(operation, t('common.msg.operation_failed'));
        }).catch(() => {
            reportGraphError(operation, t('common.msg.operation_failed'));
        }).finally(hide);
    }, [graphspace, refreshEditedGraphs, reportGraphError, t]);

    const handleSetDefault = useCallback(graph => {
        const operation = operationRef.current;
        if (!canSubmitGraphOperation(operation) || operation.scope !== listScope) return;
        api.manage.getDefaultGraph(graphspace, {
            ...scopedRequestConfig(operation), preserveThrottleStatus: true,
        }).then(res => {
            if (!isGraphOperationCurrent(operation)) return;
            if (res?.status === 429) return;
            if (res?.status !== 200) {
                reportGraphError(operation, t('common.msg.operation_failed'));
                return;
            }
            if (!operation.canSubmit) {
                reportGraphError(operation, t('graph.set_default.retry_after_recheck'), null);
                return;
            }

            const value = res.data.default_graph;
            const defaults = Array.isArray(value) ? value : [value].filter(Boolean);
            if (defaults.some(defaultGraph => defaultGraph !== graph)) {
                scopedConfirmation(operation, {
                    title: t('graph.set_default_confirm'),
                    onOk: () => setDefault(graph, operation),
                });

                return;
            }

            setDefault(graph, operation);
        }).catch(() => {
            reportGraphError(operation, t('common.msg.operation_failed'));
        });
    }, [graphspace, listScope, operationRef, reportGraphError, setDefault, t]);

    const handleBack = useCallback(() => {
        if (isPdEnabled()) {
            navigate('/graphspace');
        }
        else {
            navigate('/navigation');
        }
    }, [navigate]);

    const handleCloseGraphEditor = useCallback(() => {
        setGraphEditor(current => current === graphEditor ? null : current);
    }, [graphEditor]);

    const isSubmissionAllowed = useCallback(() => {
        const access = currentGraphAccess.current;
        return getUserChangeVersion() === userChangeVersion && Boolean(
            access?.canManage && access.activeEditor === graphEditor
        );
    }, [graphEditor, userChangeVersion]);

    const handleHideViewLayer = useCallback(() => {
        setViewSelection(null);
    }, []);

    const handleDatePickerChange = useCallback((_, val) => setDateData(val), []);
    const hasFilters = Boolean(dateData || graphname);

    const saveNickname = useCallback(async (row, nickname) => {
        const rowGraphspace = row.graphspace || graphspace;
        const fallbackError = t('common.msg.operation_failed');
        const operation = operationRef.current;
        if (!canSubmitGraphOperation(operation) || operation.scope !== listScope || rowGraphspace !== graphspace) {
            return;
        }
        let updated = false;
        try {
            const update = await api.manage.updateGraph(
                rowGraphspace,
                row.name,
                {nickname},
                graphWriteConfig(operation)
            );
            updated = update?.status === 200;
            if (!isGraphOperationCurrent(operation)) {
                if (updated) refreshEditedGraphs();
                return;
            }
            if (update?.status === 429) {
                return false;
            }
            if (!updated) {
                throw new Error(sanitizePublicError(update?.message, fallbackError));
            }

            const detail = await api.manage.getGraph(rowGraphspace, row.name, {
                ...scopedRequestConfig(operation),
                preserveThrottleStatus: true,
            });
            if (!isGraphOperationCurrent(operation)) {
                refreshEditedGraphs();
                return;
            }
            if (detail?.status === 429) {
                refreshEditedGraphs();
                return false;
            }
            if (detail?.status !== 200) {
                throw new Error(sanitizePublicError(detail?.message, fallbackError));
            }

            const serverNickname = detail.data?.nickname ?? '';
            setList(current => current?.scope === listScope ? {...current, records: current.records.map(item => (
                item.name === row.name && item.graphspace === rowGraphspace
                    ? {...item, ...detail.data, nickname: serverNickname} : item
            ))} : current);
            return serverNickname;
        }
        catch (error) {
            if (updated) refreshEditedGraphs();
            if (!isGraphOperationCurrent(operation)) return;
            const errorMessage = error?.response?.data?.message || error?.message;
            throw new Error(sanitizePublicError(errorMessage, fallbackError), {cause: error});
        }
    }, [graphspace, listScope, operationRef, refreshEditedGraphs, t]);

    const emptyState = (
        <Empty
            description={hasFilters
                ? t('graph.empty.filtered_description')
                : canManage
                    ? t('graph.empty.description')
                    : t('graph.empty.read_only_description')}
        >
            {hasFilters ? (
                <Button onClick={handleClearFilters}>
                    {t('graph.empty.clear_filters')}
                </Button>
            ) : canManage ? (
                <Space orientation='vertical' size={8}>
                    {graphCreateEnabled && (
                        <Button type='primary' onClick={showEditLayer}>
                            {t('graph.empty.create')}
                        </Button>
                    )}
                    <span className={style.empty_demo_hint}>
                        {t('graph.empty.demo_prerequisite')}
                    </span>
                    <Link to='/task'>{t('graph.empty.view_demo')}</Link>
                </Space>
            ) : null}
        </Empty>
    );

    const columns = [
        {
            title: t('graph.col.name'),
            render: row => (
                <GraphNicknameColumn
                    canEdit={canManage}
                    checking={graphAccessPending}
                    onSave={saveNickname}
                    row={row}
                    t={t}
                />
            ),
        },
        {
            title: t('graph.detail.graphspace'),
            dataIndex: 'graphspace_nickname',
            render: (nickname, row) => {
                const graphspaceName = row.graphspace || graphspace;
                return graphspaceName === DEFAULT_GRAPHSPACE
                    ? t('graphspace.default_name')
                    : getResourceDisplayName(graphspaceName, nickname);
            },
        },
        {
            title: t('graph.col.create_time'),
            dataIndex: 'create_time',
            align: 'center',
            width: 140,
            render: val => (val ? dayjs(val).format('YYYY-MM-DD') : '--'),
        },
        {
            title: t('graph.detail.update_data'),
            dataIndex: 'update_time',
            align: 'center',
            width: 140,
            render: val => (val ? dayjs(val).format('YYYY-MM-DD') : '--'),
        },
        {
            title: t('graph.col.creator'),
            dataIndex: 'creator',
            align: 'center',
            width: 140,
        },
        {
            title: t('graph.col.operation'),
            width: 420,
            align: 'center',
            render: row => {
                return (
                    <Space>
                        <Link to={`/graphspace/${graphspace}/graph/${row.name}/meta`}>
                            {t('graph.menu.meta_config')}
                        </Link>
                        {(row.default || !canManage)
                            ? <span className={style.disable}>{t('graph.menu.clear_graph')}</span>
                            : (
                                <GraphRowAction onAction={clearGraph} graph={row.name}>
                                    {t('graph.menu.clear_graph')}
                                </GraphRowAction>
                            )}
                        {(row.graphspace === 'neizhianli' || !canManage
                          || !graphCreateEnabled)
                            ? <span className={style.disable}>{t('common.action.delete')}</span>
                            : (
                                <GraphRowAction onAction={deleteGraph} graph={row.name}>
                                    {t('common.action.delete')}
                                </GraphRowAction>
                            )}
                        <GraphRowAction onAction={showSchema} graph={row.name}>
                            {t('graph.menu.view_schema')}
                        </GraphRowAction>
                        {graphDefaultMutationEnabled && (
                            row.default || !canManage
                                ? <span className={style.disable}>{t('graph.menu.set_default')}</span>
                                : (
                                    <GraphRowAction onAction={handleSetDefault} graph={row.name}>
                                        {t('graph.menu.set_default')}
                                    </GraphRowAction>
                                )
                        )}
                        {canManage && schemaCloneEnabled && row.graphspace === graphspace
                            ? <GraphRowAction onAction={showClone} graph={row}>
                                {t('graph.menu.clone')}
                            </GraphRowAction>
                            : <Tooltip title={!schemaCloneEnabled ? cloneUnavailableHint : undefined}>
                                <span className={style.disable}>{t('graph.menu.clone')}</span>
                            </Tooltip>}
                    </Space>
                );
            },
        },
    ];

    const getMenus = item => {
        const itemGraphspace = item.graphspace || graphspace;
        const immutable = itemGraphspace === 'neizhianli';
        const sampleDisabled = immutable || !canWrite || Boolean(sampleLoading);
        const canEditItem = canManage && item.graphspace === graphspace;
        return [
            {
                key: 'clear',
                danger: true,
                disabled: item.default || !canManage,
                label: item.default || !canManage
                    ? <span className={style.disable}>{t('graph.menu.clear_graph')}</span>
                    : t('graph.menu.clear_graph'),
                onClick: item.default || !canManage
                    ? undefined : () => clearGraph(item.name),
            },
            graphDefaultMutationEnabled && {
                key: 'default',
                disabled: item.default || !canManage,
                label: item.default || !canManage
                    ? <span className={style.disable}>{t('graph.menu.set_default')}</span>
                    : t('graph.menu.set_default'),
                onClick: item.default || !canManage
                    ? undefined : () => handleSetDefault(item.name),
            },
            {
                key: 'edit',
                disabled: immutable || !canEditItem,
                label: immutable || !canEditItem
                    ? <span className={style.disable}>{t('common.action.edit')}</span>
                    : t('common.action.edit'),
                onClick: immutable || !canEditItem
                    ? undefined : () => openGraphEditor('edit', item),
            },
            {
                key: 'sample-hlm',
                disabled: sampleDisabled,
                label: sampleLoading === `${item.name}:hlm`
                    ? t('graph.sample.loading') : t('graph.menu.load_hlm_sample'),
                onClick: sampleDisabled ? undefined : () => loadSample(item.name, 'hlm'),
            },
            {
                key: 'sample-rank',
                disabled: sampleDisabled,
                label: sampleLoading === `${item.name}:rank`
                    ? t('graph.sample.loading') : t('graph.menu.load_rank_sample'),
                onClick: sampleDisabled ? undefined : () => loadSample(item.name, 'rank'),
            },
            {
                key: 'sample-loader',
                disabled: sampleDisabled,
                label: sampleLoading === `${item.name}:loader`
                    ? t('graph.sample.loading') : t('graph.menu.load_loader_sample'),
                onClick: sampleDisabled ? undefined : () => loadSample(item.name, 'loader'),
            },
            {
                key: 'delete',
                danger: true,
                disabled: immutable || !canManage || !graphCreateEnabled,
                label: immutable || !canManage || !graphCreateEnabled
                    ? <span className={style.disable}>{t('common.action.delete')}</span>
                    : t('common.action.delete'),
                onClick: immutable || !canManage || !graphCreateEnabled
                    ? undefined : () => deleteGraph(item.name),
            },
            {
                key: 'clone',
                disabled: !canEditItem || !schemaCloneEnabled,
                label: !schemaCloneEnabled
                    ? <Tooltip title={cloneUnavailableHint}>{t('graph.menu.clone')}</Tooltip>
                    : t('graph.menu.clone'),
                onClick: canEditItem && schemaCloneEnabled ? () => showClone(item) : undefined,
            },
        ].filter(Boolean);
    };

    useEffect(() => {
        const controller = new AbortController();
        const {signal} = controller;
        const isCurrent = () => !signal.aborted && getUserChangeVersion() === userChangeVersion;
        setList(current => {
            const prior = current?.scope === listScope ? current : {scope: listScope, records: [], total: 0};
            return {...prior, request: signal, unavailable: false, loading: true};
        });
        const settle = updates => {
            if (isCurrent()) {
                setList(current => current?.request === signal ? {...current, ...updates, loading: false} : current);
            }
        };
        const fail = failure => {
            if (!isCurrent()) return;
            const rejected = isAuthRejected(failure);
            if (rejected) {
                setViewSelection(current => current?.scope === listScope ? null : current);
            }
            settle(rejected ? {unavailable: true, records: [], total: 0, readable: false} : {unavailable: true});
        };

        const requestConfig = {signal, suppressBusinessErrorToast: true, shouldHandleResponseEffects: isCurrent};
        // This read already follows a denial. A second forbidden response must not restart that cycle.
        if (listScope.authDenial) requestConfig.suppressAuthRevalidation = true;

        const reconcileDeletes = async () => {
            // Only a targeted lookup can prove absence. A filtered page can omit existing graphs.
            for (const {graph, confirm} of getDeferredOlapTaskCleanups(graphspace)) {
                if (!isCurrent()) return;
                try {
                    const response = await api.manage.getGraph(graphspace, graph, {
                        ...requestConfig, suppressAuthRevalidation: true,
                    });
                    if (isCurrent() && response?.status === 404 && response.data?.graph_absent === true) {
                        confirm();
                    }
                }
                catch {
                    // Keep the uncertain deletion for a later authorized read.
                }
            }
        };
        api.manage.getGraphList(graphspace, {
            create_time: dateData,
            query: graphname,
            page_no: page,
            page_size: pageSize,
        }, requestConfig).then(res => {
            if (!isCurrent()) return;
            if (res.status === 200) {
                const records = res.data.records.filter(item => !item.graphspace || item.graphspace === graphspace)
                    .map(item => ({...item, graphspace}));
                settle({records, total: res.data.total, unavailable: false, readable: true});
                void reconcileDeletes();
                return;
            }
            fail(res);
        }).catch(fail);

        return () => controller.abort();
    }, [listScope, listRevision, page, pageSize, listType, dateData, graphspace, graphname, userChangeVersion]);

    return (
        <Spin spinning={loading}>
            <TopbarPageContextSlot>
                <Radio.Group
                    role='radiogroup'
                    aria-label={t('graph.view_mode')}
                    options={[
                        {label: t('common.label.view_mode'), value: 'image'},
                        {label: t('common.label.list_mode'), value: 'list'},
                    ]}
                    optionType='button'
                    buttonStyle='solid'
                    value={listType}
                    onChange={handleListType}
                />
            </TopbarPageContextSlot>
            <PageHeader
                onBack={handleBack}
                title={t('graph.title')}
            >
                <Row justify='space-between'>
                    <Col>
                        <DatePicker
                            value={dateData ? dayjs(dateData) : null}
                            onChange={handleDatePickerChange}
                        />
                    </Col>
                    <Col>
                        <Space>
                            <Input.Search
                                onSearch={handleSearch}
                                onChange={handleSearchTextChange}
                                value={searchText}
                                placeholder={t('graph.search_placeholder')}
                            />
                        </Space>
                    </Col>
                </Row>
            </PageHeader>

            <div className='container'>
                {listUnavailable && (
                    <Alert
                        showIcon
                        type='error'
                        title={t('graph.unavailable')}
                        action={(
                            <Button size='small' onClick={handleRefresh}>
                                {t('common.action.retry')}
                            </Button>
                        )}
                    />
                )}
                {!graphCreateEnabled && (
                    <Alert
                        showIcon
                        type='info'
                        title={graphCreateUnavailableHint}
                    />
                )}
                {listType === 'image'
                    ? (
                        <>
                            {!loading && !listUnavailable && data.length === 0 && emptyState}
                            <Row gutter={[10, 10]} justify='start'>
                                {data.map(item => {
                                    const menus = getMenus(item);

                                    return (
                                        <Col span={8} key={item.name}>
                                            <GraphCard
                                                item={item}
                                                menus={menus}
                                                canMutate={canWrite}
                                                canComputeStatistics={vermeerEnabled}
                                            />
                                        </Col>
                                    );
                                })}
                                {graphCreateEnabled && canManage
                                    && data.length > 0 && (
                                    <Col span={8} key='add'>
                                        <KeyboardAction
                                            onAction={showEditLayer}
                                            aria-label={t('graph.create')}
                                        >
                                            <Card className={style.add_card}>
                                                <Space><PlusOutlined />{t('graph.create')}</Space>
                                            </Card>
                                        </KeyboardAction>
                                    </Col>
                                )}
                            </Row>
                            <br />
                            <Row justify='end'>
                                <Col>
                                    <Pagination
                                        current={pagination.current}
                                        pageSize={pagination.pageSize}
                                        total={totalGraphs}
                                        onChange={handlePagination}
                                        showSizeChanger={false}
                                    />
                                </Col>
                            </Row>
                        </>
                    )
                    : (
                        <>
                            {graphCreateEnabled && canManage && (
                                <>
                                    <Row>
                                        <Col>
                                            <Button onClick={showEditLayer} type='primary'>
                                                {t('graph.create')}
                                            </Button>
                                        </Col>
                                    </Row>
                                    <br />
                                </>
                            )}
                            <Table
                                columns={columns}
                                dataSource={data}
                                rowKey='name'
                                scroll={{x: 'max-content'}}
                                locale={{emptyText: loading || listUnavailable ? null : emptyState}}
                                pagination={{...pagination, total: totalGraphs}}
                                onChange={handleTable}
                            />
                        </>
                    )
                }
                <EditLayer
                    visible={activeEditor?.kind === 'edit'}
                    onCancel={handleCloseGraphEditor}
                    graphspace={graphEditor?.graphspace}
                    refresh={refreshEditedGraphs}
                    onCreationPartial={reportCreationPartial}
                    graph={graphEditor?.graph}
                    nickname={graphEditor?.nickname}
                    submitDisabled={!canManage}
                    isSubmissionAllowed={isSubmissionAllowed}
                />
                {(!authDenial || visibleView) && (
                    <ViewLayer
                        visible={Boolean(visibleView)}
                        onCancel={handleHideViewLayer}
                        graph={visibleView?.graph}
                        graphspace={graphspace}
                    />
                )}
                <CloneLayer open={activeEditor?.kind === 'clone'} onCancel={handleCloseGraphEditor}
                    refresh={refreshEditedGraphs} graphspace={graphEditor?.graphspace} graph={graphEditor?.graph}
                    nickname={graphEditor?.nickname} submitDisabled={!canManage}
                    isSubmissionAllowed={isSubmissionAllowed} />
                <ClearGraphConfirmModal
                    open={Boolean(visibleClear)}
                    submitDisabled={!canManage}
                    graphspace={graphspace}
                    graph={visibleClear?.graph || ''}
                    onCancel={handleClearCancel}
                    onSuccess={handleClearSuccess}
                    onConfirm={handleClearConfirm}
                />
            </div>
        </Spin>
    );
};

export default Graph;
