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

import {Alert, Button, Modal, Form, Input, Radio, Select, Spin, message} from 'antd';
import {useState, useEffect, useCallback, useLayoutEffect, useMemo, useRef} from 'react';
import {useTranslation} from 'react-i18next';
import * as api from '../../api/index';
import * as rules from '../../utils/rules';
import {BUILTIN_SCHEMA_TEMPLATES} from '../Schema/builtinSchemaTemplates';
import {toGraphSchemaGroovy} from '../Schema/schemaGroovy';
import {getResourceAlias} from '../../utils/displayName';
import {isPdEnabled} from '../../utils/config';
import {getDeferredOlapTaskCleanup} from '../../modules/algorithm/olapTaskRegistry';

const graphDialogRequest = shouldHandleResponseEffects => ({
    suppressBusinessErrorToast: true,
    preserveThrottleStatus: true,
    shouldHandleResponseEffects,
});

const checkGraphNameReuse = async (graphspace, graph, stillAllowed) => {
    const cleanup = getDeferredOlapTaskCleanup(graphspace, graph);
    if (!cleanup) return 'available';
    if (cleanup.inFlight) return 'waiting';

    // Resolve the old generation before sending a same-name creation, not after its reply.
    try {
        const response = await api.manage.getGraph(graphspace, graph, graphDialogRequest(stillAllowed));
        if (response?.status === 429) return 'throttled';
        if (response?.status !== 404 || response.data?.graph_absent !== true || !stillAllowed()) return 'waiting';
        cleanup.confirm();
        return getDeferredOlapTaskCleanup(graphspace, graph) ? 'waiting' : 'available';
    }
    catch {
        return 'waiting';
    }
};
const GRAPH_ALIAS_LIMIT = 48;
const DUPLICATE_SCHEMA_TEMPLATE
    = 'Cannot create schema template since it has been created';

const normalizeSchema = schema => String(schema ?? '').replace(/\s+/g, ' ').trim();

const isEquivalentBuiltinSchema = (actual, expected) => (
    normalizeSchema(toGraphSchemaGroovy(actual)) === normalizeSchema(toGraphSchemaGroovy(expected))
);

const errorMessage = error => (
    error?.response?.data?.message || error?.data?.message || error?.message
);

const isDuplicateSchemaError = error => (
    (error?.message || error?.response?.data?.message) === DUPLICATE_SCHEMA_TEMPLATE
);

const prefillAlias = (form, value) => {
    if (!form.isFieldTouched('nickname')) {
        form.setFields([{name: 'nickname', value, touched: false}]);
    }
};

const allowSubmission = () => true;

const cloneAlias = (graph, suffix, ...aliases) => {
    const source = aliases.find(alias => typeof alias === 'string' && alias
        && rules.hasOnlyPropertyNameCharacters(alias)) || graph;
    return source.slice(0, GRAPH_ALIAS_LIMIT - suffix.length) + suffix;
};

export const validateGraphFields = async form => {
    try {
        return await form.validateFields();
    }
    catch (error) {
        if (Array.isArray(error?.errorFields)) {
            return null;
        }
        throw error;
    }
};

const EditLayer = ({
    visible,
    onCancel,
    refresh,
    onCreationPartial,
    graphspace,
    graph,
    nickname,
    submitDisabled = false,
    isSubmissionAllowed = allowSubmission,
    validateForm = validateGraphFields,
}) => {
    const [schemaList, setSchemaList] = useState([]);
    const [schemaLoading, setSchemaLoading] = useState(false);
    const [schemaError, setSchemaError] = useState(false);
    const [loading, setLoading] = useState(false);
    const [detail, setDetail] = useState(null);
    const detailRequest = useRef(null);
    const editorScope = useMemo(() => ({graphspace, graph, visible}), [graphspace, graph, visible]);
    const currentEditor = useRef(null);
    useLayoutEffect(() => {
        currentEditor.current = editorScope;
        return () => { currentEditor.current = null; };
    }, [editorScope]);
    const detailStatus = detail?.scope === editorScope ? detail.status : 'loading';
    const initialAlias = detail?.initialAlias;
    const [form] = Form.useForm();
    const {t} = useTranslation();
    const pdMode = isPdEnabled();
    const schemaOptions = useMemo(() => {
        const savedNames = new Set(pdMode ? schemaList.map(item => item.name) : []);
        const builtins = Object.keys(BUILTIN_SCHEMA_TEMPLATES)
            .filter(name => !savedNames.has(name))
            .map(name => ({label: t(`schema_template.builtin.${name}`), value: name}));
        const saved = pdMode
            ? schemaList
                .map(item => ({label: item.name, value: item.name}))
            : [];

        return [...builtins, ...saved];
    }, [pdMode, schemaList, t]);

    const confirmBuiltinTemplate = useCallback(async (name, expectedSchema, canContinue) => {
        if (!canContinue()) return false;
        const res = await api.manage.getSchema(graphspace, name, graphDialogRequest(canContinue));
        if (res?.status === 429) return false;
        if (res?.status !== 200) {
            throw new Error(res?.message || t('graph.form.schema_verify_failed'));
        }
        if (!isEquivalentBuiltinSchema(res.data?.schema, expectedSchema)) {
            throw new Error(t('graph.form.schema_conflict', {name}));
        }
        return true;
    }, [graphspace, t]);

    const ensureBuiltinTemplate = useCallback(async (name, expectedSchema, canContinue) => {
        const listedTemplate = schemaList.find(item => item.name === name);
        if (listedTemplate) {
            if (listedTemplate.schema !== undefined) {
                if (!isEquivalentBuiltinSchema(listedTemplate.schema, expectedSchema)) {
                    throw new Error(t('graph.form.schema_conflict', {name}));
                }
                return true;
            }
            return confirmBuiltinTemplate(name, expectedSchema, canContinue);
        }

        let result;
        try {
            result = await api.manage.addSchema(graphspace, {
                name,
                schema: expectedSchema,
            }, graphDialogRequest(canContinue));
        }
        catch (error) {
            if (isDuplicateSchemaError(error)) {
                return confirmBuiltinTemplate(name, expectedSchema, canContinue);
            }
            throw new Error(errorMessage(error) || t('graph.form.schema_create_failed'), {cause: error});
        }

        if (result?.status === 429) return false;
        if (result?.status === 200) return true;
        if (isDuplicateSchemaError(result)) {
            return confirmBuiltinTemplate(name, expectedSchema, canContinue);
        }
        throw new Error(result?.message || t('graph.form.schema_create_failed'));
    }, [confirmBuiltinTemplate, graphspace, schemaList, t]);

    const loadSchemaTemplates = useCallback(() => {
        setSchemaList([]);
        setSchemaError(false);
        if (!pdMode) {
            setSchemaLoading(false);
            return;
        }
        setSchemaLoading(true);
        const isCurrent = () => currentEditor.current === editorScope;
        api.manage.getSchemaList(graphspace, {page_size: -1},
            graphDialogRequest(() => isCurrent() && isSubmissionAllowed())).then(res => {
            if (!isCurrent()) return;
            if (res?.status === 200) {
                setSchemaList(res.data.records);
                return;
            }
            setSchemaError(true);
        }).catch(() => {
            if (isCurrent()) setSchemaError(true);
        }).finally(() => {
            if (isCurrent()) setSchemaLoading(false);
        });
    }, [editorScope, graphspace, isSubmissionAllowed, pdMode]);
    const chooseSchema = useCallback(() => {
        form.setFieldValue('sample', undefined);
    }, [form]);
    const chooseSample = useCallback(() => {
        form.setFieldValue('schema', undefined);
    }, [form]);

    const loadGraphDetail = useCallback(async () => {
        const request = Symbol('graph-detail');
        detailRequest.current = request;
        const isCurrent = () => currentEditor.current === editorScope && detailRequest.current === request;
        setDetail({scope: editorScope, status: 'loading'});
        try {
            const result = await api.manage.getGraph(graphspace, graph,
                graphDialogRequest(() => isCurrent() && isSubmissionAllowed()));
            if (!isCurrent()) {
                return;
            }
            if (result?.status !== 200 || result.data?.name !== graph ||
                (result.data.graphspace && result.data.graphspace !== graphspace)) {
                setDetail({scope: editorScope, status: 'failed'});
                return;
            }
            // Hubble can fill the detail nickname with the graph name; the card has the profile alias.
            const initialAlias = getResourceAlias(graph, result.data.nickname) || getResourceAlias(graph, nickname);
            prefillAlias(form, initialAlias);
            setDetail({scope: editorScope, status: 'ready', initialAlias});
        }
        catch {
            if (isCurrent()) {
                setDetail({scope: editorScope, status: 'failed'});
            }
        }
    }, [editorScope, form, graph, graphspace, isSubmissionAllowed, nickname]);

    const onFinish = useCallback(async () => {
        const request = detailRequest.current;
        if (submitDisabled || !isSubmissionAllowed() || (graph && detailStatus !== 'ready')) {
            return;
        }
        if (graph && (form.getFieldValue('nickname') ?? '') === initialAlias) {
            onCancel();
            return;
        }
        const isCurrent = () => currentEditor.current === editorScope &&
            (!graph || detailRequest.current === request);
        const canContinue = () => isCurrent() && isSubmissionAllowed();
        let values;
        try {
            values = await validateForm(form);
        }
        catch {
            if (canContinue()) message.error(t('common.msg.operation_failed'));
            return;
        }
        if (!values || !canContinue()) {
            return;
        }
        setLoading(true);

        if (graph) {
            api.manage.updateGraph(
                graphspace,
                graph,
                {nickname: values.nickname},
                graphDialogRequest(canContinue)
            ).then(res => {
                if (res?.status === 200) {
                    refresh();
                }
                if (!isCurrent()) return;
                setLoading(false);
                if (!canContinue() || res?.status === 429) return;
                if (res?.status === 200) {
                    message.success(t('graph.form.update_success'));
                    onCancel();
                    return;
                }
                message.error(res?.message || t('common.msg.operation_failed'));
            }).catch(() => {
                if (!isCurrent()) return;
                setLoading(false);
                if (canContinue()) message.error(t('common.msg.operation_failed'));
            });
            return;
        }

        const sample = values.sample === 'none' ? undefined : values.sample;
        const savedTemplate = pdMode && schemaList.some(item => item.name === values.schema);
        const builtinSchema = savedTemplate ? undefined : BUILTIN_SCHEMA_TEMPLATES[values.schema];
        const ensureTemplate = pdMode && builtinSchema
            ? ensureBuiltinTemplate(values.schema, builtinSchema, canContinue)
            : Promise.resolve(true);

        ensureTemplate.then(async verified => {
            if (!verified || !canContinue()) return null;
            const graphRequest = {...values, auth: false, graphspace};
            delete graphRequest.sample;
            if (!pdMode) {
                delete graphRequest.schema;
            }
            const reuse = await checkGraphNameReuse(graphspace, values.graph, canContinue);
            if (!canContinue() || reuse === 'throttled') return null;
            if (reuse === 'waiting') {
                message.error(t('graph.form.wait_for_previous_deletion'));
                return null;
            }
            const result = await api.manage.addGraph(graphspace, graphRequest, graphDialogRequest(canContinue));
            if (result?.status === 429) return null;
            if (!result) throw new Error(t('common.msg.operation_failed'));
            const initializationRequest = {...graphDialogRequest(canContinue), suppressThrottleWarning: true};
            if (result.status === 200 && sample) {
                try {
                    if (!canContinue()) throw new Error(t('graph.form.sample_apply_failed'));
                    const sampleResult = await api.manage.loadSampleGraph(
                        graphspace,
                        values.graph,
                        sample,
                        initializationRequest
                    );
                    if (sampleResult?.status !== 200) {
                        const detail = sampleResult?.status === 429 ? null : sampleResult?.message;
                        throw new Error(detail || t('graph.form.sample_apply_failed'));
                    }
                    result.sampleResult = sampleResult;
                }
                catch (error) {
                    const partialError = error instanceof Error
                        ? error
                        : new Error(errorMessage(error) || t('graph.form.sample_apply_failed'));
                    partialError.graphCreated = true;
                    partialError.noticeKey = 'graph.form.sample_apply_failed';
                    throw partialError;
                }
            }
            if (result.status !== 200 || pdMode || !builtinSchema) {
                return result;
            }
            try {
                if (!canContinue()) throw new Error(t('graph.form.schema_apply_failed'));
                const schemaResult = await api.manage.addGraphSchema(
                    graphspace,
                    values.graph,
                    {'schema-groovy': toGraphSchemaGroovy(builtinSchema)},
                    initializationRequest
                );
                if (schemaResult?.status !== 200) {
                    const detail = schemaResult?.status === 429 ? null : schemaResult?.message;
                    throw new Error(detail || t('graph.form.schema_apply_failed'));
                }
            }
            catch (error) {
                const messageText = errorMessage(error)
                    || t('graph.form.schema_apply_failed');
                const partialError = error instanceof Error
                    ? error
                    : new Error(messageText);
                if (!partialError.message) {
                    partialError.message = messageText;
                }
                partialError.graphCreated = true;
                partialError.noticeKey = 'graph.form.schema_apply_failed';
                throw partialError;
            }
            return result;
        }).then(res => {
            if (res?.status === 200) refresh();
            if (!isCurrent()) return;
            setLoading(false);
            if (!canContinue() || !res) return;
            if (res.status === 200) {
                if (res.sampleResult?.data) {
                    message.success(t('graph.sample.success', {
                        vertices: res.sampleResult.data.vertices,
                        edges: res.sampleResult.data.edges,
                    }));
                }
                else {
                    message.success(t('graph.form.create_success'));
                }
                onCancel();
                return;
            }
            message.error(res.message);
        }).catch(error => {
            if (error.graphCreated) {
                refresh();
                onCreationPartial?.(error.noticeKey);
            }
            if (!isCurrent()) return;
            setLoading(false);
            if (error.graphCreated) {
                onCancel();
            }
            if (canContinue() && (!error.graphCreated || !onCreationPartial)) {
                message.error(error.message || t('common.msg.operation_failed'));
            }
        });
    }, [
        detailStatus,
        editorScope,
        ensureBuiltinTemplate,
        form,
        graph,
        graphspace,
        initialAlias,
        isSubmissionAllowed,
        onCancel,
        onCreationPartial,
        pdMode,
        refresh,
        schemaList,
        submitDisabled,
        t,
        validateForm,
    ]);

    useEffect(() => {
        if (!visible) {
            return undefined;
        }
        form.resetFields();
        setLoading(false);
        if (graph) {
            form.setFieldValue('graph', graph);
            loadGraphDetail();
        }
        return () => { detailRequest.current = null; };
    }, [visible, graph, form, loadGraphDetail]);

    useEffect(() => {
        if (visible && !graph) {
            loadSchemaTemplates();
        }
    }, [visible, graph, loadSchemaTemplates]);

    return (
        <Modal
            open={visible}
            onCancel={onCancel}
            title={graph ? t('graph.form.title_edit') : t('graph.form.title_create')}
            destroyOnHidden
            width={600}
            onOk={onFinish}
            confirmLoading={loading}
            okButtonProps={{disabled: submitDisabled || Boolean(graph && detailStatus !== 'ready')}}
            mask={{closable: false}}
        >
            {submitDisabled && <p role='status'>{t('graph.form.permission_pending')}</p>}
            {graph && detailStatus === 'loading' && (
                <p role='status'>{t('graph.form.detail_loading')}</p>
            )}
            {graph && detailStatus === 'failed' && (
                <Alert type='error' showIcon title={t('graph.form.detail_load_failed')} action={
                    <Button size='small' onClick={loadGraphDetail}>{t('graph.form.detail_retry')}</Button>
                } />
            )}
            <Form
                form={form}
                labelCol={{span: 6}}
                preserve={false}
            >
                <Form.Item
                    label={t('graph.form.name')}
                    extra={t('graph.form.name_help')}
                    rules={[rules.required(), rules.isName, {type: 'string', max: 48}]}
                    name='graph'
                >
                    <Input placeholder={t('graph.form.name_placeholder')} disabled={graph} />
                </Form.Item>
                <Form.Item
                    label={t('graph.form.nickname')}
                    extra={t('graph.form.nickname_help')}
                    // Keep this validation aligned with Server GraphManager.checkNickname().
                    rules={[rules.isPropertyName(), {type: 'string', max: GRAPH_ALIAS_LIMIT}]}
                    name='nickname'
                >
                    <Input placeholder={t('graph.form.nickname_placeholder')} />
                </Form.Item>
                {!graph && (
                    <>
                        {schemaError && (
                            <Alert
                                type='error'
                                showIcon
                                title={t('graph.form.schema_load_failed')}
                                description={t('graph.form.schema_optional_hint')}
                                action={(
                                    <Button size='small' onClick={loadSchemaTemplates}>
                                        {t('graph.form.schema_retry')}
                                    </Button>
                                )}
                            />
                        )}
                        <Form.Item
                            label={t('graph.form.schema')}
                            name='schema'
                            extra={(
                                <span>
                                    {t('graph.form.schema_optional_hint')}{' '}
                                    <a href={`/graphspace/${graphspace}/schema?create=true`}>
                                        {t('graph.form.schema_create')}
                                    </a>
                                </span>
                            )}
                        >
                            <Select
                                loading={schemaLoading}
                                disabled={schemaLoading || schemaError}
                                allowClear
                                placeholder={t('graph.form.schema_placeholder')}
                                options={schemaOptions}
                                onChange={chooseSchema}
                            />
                        </Form.Item>
                        <Form.Item
                            label={t('graph.form.sample')}
                            name='sample'
                            extra={t('graph.form.sample_hint')}
                        >
                            <Radio.Group
                                onChange={chooseSample}
                            >
                                <Radio value='hlm'>{t('graph.form.sample_hlm')}</Radio>
                                <Radio value='rank'>{t('graph.form.sample_rank')}</Radio>
                                <Radio value='loader'>{t('graph.form.sample_loader')}</Radio>
                                <Radio value='none'>{t('graph.form.sample_none')}</Radio>
                            </Radio.Group>
                        </Form.Item>
                    </>
                )}
            </Form>
        </Modal>
    );
};

const ViewLayer = ({visible, onCancel, graphspace, graph}) => {
    const [info, setInfo] = useState('');
    const [loading, setLoading] = useState(false);
    const [loadError, setLoadError] = useState(false);
    const [exporting, setExporting] = useState(false);
    const [exportError, setExportError] = useState(false);
    const requestToken = useRef(null);
    const exportRequest = useRef(null);
    const {t} = useTranslation();

    const loadSchema = useCallback(() => {
        const token = Symbol('graph-schema');
        requestToken.current = token;
        setInfo('');
        setLoadError(false);
        setLoading(true);
        api.manage.getGraphSchema(graphspace, graph).then(res => {
            if (requestToken.current !== token) {
                return;
            }
            if (res.status === 200) {
                setInfo(res.data.schema);
                return;
            }
            setLoadError(true);
        }).catch(() => {
            if (requestToken.current === token) {
                setLoadError(true);
            }
        }).finally(() => {
            if (requestToken.current === token) {
                setLoading(false);
            }
        });
    }, [graphspace, graph]);

    const exportSchema = useCallback(() => {
        const token = Symbol('graph-schema-export');
        exportRequest.current = token;
        setExportError(false);
        setExporting(true);
        api.manage.exportSchema(graphspace, graph).then(content => {
            if (exportRequest.current !== token) {
                return;
            }
            const blob = new Blob([content], {type: 'text/plain;charset=utf-8'});
            const url = URL.createObjectURL(blob);
            const anchor = document.createElement('a');
            anchor.href = url;
            anchor.download = `${graphspace}-${graph}-schema.groovy`;
            anchor.click();
            URL.revokeObjectURL(url);
        }).catch(() => {
            if (exportRequest.current === token) {
                setExportError(true);
            }
        }).finally(() => {
            if (exportRequest.current === token) {
                setExporting(false);
            }
        });
    }, [graphspace, graph]);

    useEffect(() => {
        if (!visible) {
            return;
        }
        exportRequest.current = null;
        setExporting(false);
        setExportError(false);
        loadSchema();
        return () => {
            requestToken.current = null;
            exportRequest.current = null;
        };
    }, [visible, loadSchema]);

    return (
        <Modal
            open={visible}
            onCancel={onCancel}
            title={t('graph.menu.view_schema')}
            width={600}
            onOk={onCancel}
            footer={null}
            mask={{closable: false}}
        >
            {loadError && (
                <Alert
                    type='error'
                    showIcon
                    title={t('graph.schema_view.load_failed')}
                    action={(
                        <Button size='small' onClick={loadSchema}>
                            {t('graph.schema_view.retry')}
                        </Button>
                    )}
                />
            )}
            {exportError && (
                <Alert
                    type='error'
                    showIcon
                    title={t('graph.schema_view.export_failed')}
                />
            )}
            <Spin spinning={loading}>
                <pre>{info}</pre>
            </Spin>
            <Button
                onClick={exportSchema}
                loading={exporting}
                disabled={loading || loadError || !info}
            >
                {t('graph.schema_view.export')}
            </Button>
        </Modal>
    );
};

const CloneLayer = ({
    open, onCancel, refresh, graphspace, graph, nickname,
    submitDisabled = false, isSubmissionAllowed = allowSubmission,
}) => {
    const [form] = Form.useForm();
    const [loading, setLoading] = useState(false);
    const [sourceLoading, setSourceLoading] = useState(false);
    const generation = useRef(0);
    const {t} = useTranslation();

    useLayoutEffect(() => {
        generation.current += 1;
        setLoading(false);
        setSourceLoading(open);
        if (!open) return;
        form.resetFields();
        const suffix = t('graph.clone.nickname_suffix');
        prefillAlias(form, cloneAlias(graph, suffix, nickname));
        let active = true;
        const canHandleResponse = () => active && isSubmissionAllowed();
        api.manage.getGraph(graphspace, graph, graphDialogRequest(canHandleResponse)).then(res => {
            if (canHandleResponse() && res?.status === 200) {
                const detailAlias = getResourceAlias(graph, res.data?.nickname);
                prefillAlias(form, cloneAlias(graph, suffix, detailAlias, nickname));
            }
        }).catch(() => {}).finally(() => {
            if (active) setSourceLoading(false);
        });
        return () => { active = false; generation.current += 1; };
    }, [open, graphspace, graph, nickname, form, t, isSubmissionAllowed]);

    const handleClone = async () => {
        if (submitDisabled || !isSubmissionAllowed()) return;
        const requestGeneration = generation.current;
        let values;
        try {
            values = await form.validateFields();
        }
        catch {
            return;
        }
        if (requestGeneration !== generation.current || !isSubmissionAllowed()) return;
        setLoading(true);
        try {
            const isCurrent = () => requestGeneration === generation.current && isSubmissionAllowed();
            const reuse = await checkGraphNameReuse(graphspace, values.name, isCurrent);
            if (!isCurrent() || reuse === 'throttled') return;
            if (reuse === 'waiting') {
                message.error(t('graph.form.wait_for_previous_deletion'));
                return;
            }
            const res = await api.manage.cloneGraph(graphspace, graph, {
                graphspace, name: values.name, nickname: values.nickname, load_data: 0,
            }, graphDialogRequest(isCurrent));
            if (res?.status === 200) refresh();
            if (!isCurrent() || res?.status === 429) return;
            if (res?.status !== 200) {
                message.error(res?.message || t('graph.clone.failed'));
                return;
            }
            message.success(t('graph.clone.success'));
            onCancel();
        }
        catch (error) {
            if (requestGeneration === generation.current && isSubmissionAllowed()) {
                message.error(error?.response?.data?.message || t('graph.clone.failed'));
            }
        }
        finally {
            if (requestGeneration === generation.current) setLoading(false);
        }
    };

    return (
        <Modal open={open} onCancel={onCancel} title={t('graph.clone.title')}
            width={600} onOk={handleClone} confirmLoading={loading} destroyOnHidden
            okButtonProps={{disabled: submitDisabled}}>
            {submitDisabled && <p role='status'>{t('graph.form.permission_pending')}</p>}
            <Alert type='info' showIcon title={t('graph.clone.schema_only')} />
            <Form form={form} labelCol={{span: 6}} preserve={false}>
                <Form.Item label={t('graph.clone.name')} name='name'
                    rules={[rules.required(), rules.isName, {type: 'string', max: 48}, {
                        validator: (_, value) => value !== graph ? Promise.resolve()
                            : Promise.reject(new Error(t('graph.clone.name_duplicate'))),
                    }]}>
                    <Input placeholder={t('graph.clone.name_duplicate')} />
                </Form.Item>
                <Form.Item label={t('graph.clone.nickname_label')} name='nickname'
                    rules={[rules.required(), rules.isPropertyName(), {type: 'string', max: GRAPH_ALIAS_LIMIT}]}>
                    <Input aria-busy={sourceLoading} />
                </Form.Item>
            </Form>
        </Modal>
    );
};

export {EditLayer, ViewLayer, CloneLayer};
