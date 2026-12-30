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

import {Button, Form, Select, Input, Space} from 'antd';
import {useCallback, useState, useEffect} from 'react';
import {useTranslation} from 'react-i18next';
import {FormListAdd, FormListRemove} from '../../../components/FormListAction';
import * as rules from '../../../utils/rules';
import {indexTypeOptions} from './config';

const ExistingIndexRemove = ({
    item, index, showList, setShowList, getFieldValue, setFieldValue, children,
}) => {
    const handleClick = useCallback(() => {
        const next = showList.filter((_, itemIndex) => itemIndex !== index);
        setShowList(next);
        setFieldValue('remove_property_indexes', [
            ...(getFieldValue('remove_property_indexes') ?? []),
            item.name,
        ]);
    }, [getFieldValue, index, item.name, setFieldValue, setShowList, showList]);

    return <Button type='link' onClick={handleClick}>{children}</Button>;
};

const RelatePropertyIndex = ({selectedPropertyList, propertyList, exist, isEdit, primaryKeys}) => {
    const {t} = useTranslation();
    const form = Form.useFormInstance();
    const listName = isEdit ? 'append_property_indexes' : 'property_indexes';
    const [showList, setShowList] = useState([]);
    const rangeTypes = ['BYTE', 'INT', 'LONG', 'FLOAT', 'DOUBLE', 'DATE'];
    const propertyMap = {};

    for (let item of propertyList) {
        propertyMap[item.value] = item.data_type;
    }

    const editingPrimaryKey = isEdit && primaryKeys?.length > 0;
    const isRangeField = field => rangeTypes.includes(propertyMap[field]);
    const alwaysExcludesFullKey = type => type === 'SECONDARY' || type === 'UNIQUE';
    const getPropertyList = type => selectedPropertyList.filter(item => {
        if (!isEdit && primaryKeys?.includes(item.value)) {
            return false;
        }
        if (alwaysExcludesFullKey(type)) {
            return primaryKeys?.length !== 1 || primaryKeys[0] !== item.value;
        }
        return type === 'SHARD'
            || (type === 'RANGE' && isRangeField(item.value))
            || (type === 'SEARCH' && propertyMap[item.value] === 'TEXT');
    });

    const checkPrimaryKeys = type => ({
        validator(_, fields) {
            if (!fields?.length) {
                return Promise.resolve();
            }
            // IndexLabelBuilder permits a full key in SHARD only with a numeric or date field.
            const restricted = alwaysExcludesFullKey(type)
                || (type === 'SHARD' && !fields.some(isRangeField));
            const selected = new Set(fields);
            if (restricted && primaryKeys.every(key => selected.has(key))) {
                return Promise.reject(new Error(
                    `${t('common.validation.invalid_data_format')} (${t('schema.vertex.col.primary_keys')})`
                ));
            }
            return Promise.resolve();
        },
    });

    const updateIndexType = (row, type) => {
        const path = [listName, row, 'fields'];
        const fields = form.getFieldValue(path);
        if (!Array.isArray(fields)) {
            return;
        }
        const options = new Set(getPropertyList(type).map(item => item.value));
        const compatible = fields.filter(field => options.has(field));
        const next = type === 'RANGE' || type === 'SEARCH' ? compatible.slice(-1) : compatible;
        if (next.length !== fields.length) {
            form.setFieldValue(path, next);
        }
    };

    const checkDuplicate = () => ({
        validator(_, value) {
            const existName = showList.map(item => item.name);
            if (value === undefined) {
                return Promise.resolve();
            }

            for (let item of value) {
                if (item === undefined || !item.name) {
                    return Promise.resolve();
                }

                if (existName.includes(item.name)) {
                    return Promise.reject(new Error(t('schema.validation.duplicate_index')));
                }

                existName.push(item.name);
            }

            return Promise.resolve();
        },
    });

    useEffect(() => {
        setShowList(exist);
    }, [exist]);

    return (
        <>
            {isEdit && (
                <>
                    <Form.Item noStyle>
                        {showList.map((item, index) => (
                            <Space key={item.name} align='baseline'>
                                <Form.Item
                                    className="form_attr_select"
                                >
                                    <Input placeholder={t('schema.index.col.name')} value={item.name} disabled />
                                </Form.Item>
                                <Form.Item
                                    className="form_attr_select"
                                >
                                    <Select
                                        options={indexTypeOptions}
                                        disabled
                                        value={item.type}
                                    />
                                </Form.Item>
                                <Form.Item
                                    className="form_attr_select"
                                >
                                    <Select
                                        value={item.fields}
                                        mode='multiple'
                                        disabled
                                    />
                                </Form.Item>
                                <Form.Item noStyle shouldUpdate>
                                    {({getFieldValue, setFieldValue}) => {
                                        return (
                                            <ExistingIndexRemove
                                                item={item}
                                                index={index}
                                                showList={showList}
                                                setShowList={setShowList}
                                                getFieldValue={getFieldValue}
                                                setFieldValue={setFieldValue}
                                            >
                                                {t('common.action.delete')}
                                            </ExistingIndexRemove>
                                        );
                                    }}
                                </Form.Item>
                            </Space>
                        ))}
                    </Form.Item>
                    <Form.Item name='remove_property_indexes' hidden />
                </>
            )}
            <Form.List name={listName} rules={[checkDuplicate]}>
                {(fields, {add, remove}, {errors}) => (
                    <>
                        {fields.map(field => (
                            <Space key={field.key} align='baseline'>
                                <Form.Item className='form_attr_select' name={[field.name, 'name']}>
                                    <Input placeholder={t('schema.index.col.name')} />
                                </Form.Item>
                                <Form.Item className='form_attr_select' name={[field.name, 'type']}>
                                    <Select
                                        options={indexTypeOptions}
                                        onChange={type => updateIndexType(field.name, type)}
                                    />
                                </Form.Item>
                                <Form.Item noStyle shouldUpdate>
                                    {({getFieldValue}) => {
                                        const typePath = [listName, field.name, 'type'];
                                        const type = getFieldValue(typePath);
                                        const fieldRules = [{...rules.required(), type: 'array', min: 1}];
                                        if (editingPrimaryKey) {
                                            fieldRules.push(checkPrimaryKeys(type));
                                        }
                                        return (
                                            <Form.Item
                                                className='form_attr_select'
                                                name={[field.name, 'fields']}
                                                dependencies={editingPrimaryKey ? [typePath] : undefined}
                                                rules={fieldRules}
                                            >
                                                <Select
                                                    options={getPropertyList(type)}
                                                    mode='multiple'
                                                    maxCount={type === 'RANGE' || type === 'SEARCH' ? 1 : undefined}
                                                />
                                            </Form.Item>
                                        );
                                    }}
                                </Form.Item>
                                <FormListRemove remove={remove} index={field.name}>
                                    {t('common.action.delete')}
                                </FormListRemove>
                            </Space>
                        ))}
                        <Form.ErrorList errors={errors} />
                        <FormListAdd add={add}>
                            +{t('common.action.add')}
                        </FormListAdd>
                    </>
                )}
            </Form.List>
        </>
    );
};

export default RelatePropertyIndex;
