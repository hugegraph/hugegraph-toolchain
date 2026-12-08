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

import {assignBrowserLocation, replaceBrowserLocation} from '../utils/browserNavigation';
import axios from 'axios';
import {message} from 'antd';
import JSONbig from 'json-bigint';
import _ from 'lodash';
import i18n from '../i18n';
import * as user from '../utils/user';
import {withLanguageHeader} from './languageHeader';
import {showThrottleWarning} from './throttleWarning';
import {AUTH_REVALIDATE_EVENT} from '../utils/authEvents';
import {isAuthEnabled} from '../utils/config';
import {sanitizePublicError} from '../utils/publicError';

const isJsonResponse = headers => {
    const contentType = headers?.['content-type'] || headers?.['Content-Type'] || '';
    return contentType.includes('application/json');
};

const parseResponse = (data, headers) => {
    if (!data || !isJsonResponse(headers)) {
        return data;
    }
    return JSONbig.parse(data);
};

const redirectToLogin = () => {
    const logoutTransition = user.isLogoutTransition();
    user.clearLogin();
    if (logoutTransition) {
        sessionStorage.removeItem('redirect');
        replaceBrowserLocation('/login');
        return;
    }
    if (window.location.pathname !== '/login') {
        const redirect = `${window.location.pathname}${window.location.search}`
                         + window.location.hash;
        sessionStorage.setItem('redirect', redirect);
        assignBrowserLocation(`/login?redirect=${encodeURIComponent(redirect)}`);
    }
};

const showRequestError = res => {
    const errorMessage = res?.message;
    if (!errorMessage) {
        message.error(i18n.t('request.failed'));
        return;
    }
    const path = typeof res?.path === 'string' ? res.path.trim() : '';
    const key = path ? 'request.error_with_path' : 'request.error';
    message.error(i18n.t(key, {
        message: errorMessage,
        path,
    }));
};

const sanitizeResponseError = response => {
    const data = response?.data;
    if (!data || typeof data !== 'object') {
        return;
    }
    if (typeof data.message === 'string') {
        data.message = sanitizePublicError(data.message);
    }
    if (typeof data.path === 'string') {
        data.path = sanitizePublicError(data.path);
    }
};

const isUnauthorizedError = error => {
    return error.response?.status === 401
           || error.response?.data?.status === 401
           || error.message?.includes('status code 401');
};

const isLoginRequest = config => config?.url?.endsWith('/auth/login');
const shouldHandleResponseEffects = config => config?.shouldHandleResponseEffects?.() !== false;
// Bootstrap retries own inline feedback; other requests retain rate-limit warnings.
const isSilentConfigRequest = config => config?.url === '/config'
    && config?.suppressBusinessErrorToast === true;

// A caller handling partial success can report the throttled step in context.
const shouldWarnOnThrottle = config => !config?.suppressThrottleWarning && !isSilentConfigRequest(config);

const showLoginAuthError = response => {
    const errorMessage = response?.data?.message;
    message.error(!_.isEmpty(errorMessage) ? errorMessage : i18n.t('request.failed'));
};

const handleUnauthorizedResponse = (response, config) => {
    if (!shouldHandleResponseEffects(config)) return;
    if (isLoginRequest(config)) {
        showLoginAuthError(response);
    }
    else if (isAuthEnabled()) {
        redirectToLogin();
    }
    else {
        showRequestError(response?.data);
    }
};

const notifyForbidden = config => {
    if (!config?.suppressAuthRevalidation && !config?.url?.includes('/auth/context')) {
        window.dispatchEvent(new CustomEvent(AUTH_REVALIDATE_EVENT));
    }
};

// Fetch-based streaming requests share the same session and permission handling.
export const handleRequestAuthStatus = status => {
    if (Number(status) === 401 && isAuthEnabled()) {
        redirectToLogin();
    }
    else if (Number(status) === 403) {
        notifyForbidden();
    }
};

// Axios buildURL un-escapes [ and ] in query strings, but Tomcat rejects raw
// brackets in the request target with a plain 400, so encode every character.
const serializeParams = params => {
    const parts = [];
    Object.entries(params || {}).forEach(([key, value]) => {
        if (value === undefined || value === null) {
            return;
        }
        const values = Array.isArray(value) ? value : [value];
        values.forEach(v => {
            parts.push(encodeURIComponent(key) + '=' + encodeURIComponent(v));
        });
    });
    return parts.join('&');
};

const instance = axios.create({
    baseURL: '/api/v1.3',
    withCredentials: true,
    paramsSerializer: serializeParams,
    // Backend times out after 30s; keep this slightly higher to receive its error body.
    timeout: 31000,
    transformResponse: [parseResponse],
});

instance.interceptors.request.use(
    config => {
        config.headers = withLanguageHeader(config.headers);
        if (!config.headers['Content-Type']) {
            if (config.data !== undefined) {
                config.data = JSON.stringify(config.data);
            }
            config.headers = {
                ...config.headers,
                'Content-Type': 'application/json;charset=UTF-8',
            };
        }
        return config;
    },
    error => {
        return Promise.reject(error);
    }
);

instance.interceptors.response.use(
    response => {
        sanitizeResponseError(response);
        const handleEffects = shouldHandleResponseEffects(response.config);
        if (response.status === 401 || response.data?.status === 401) {
            handleUnauthorizedResponse(response, response.config);
            return Promise.reject(response);
        }
        else if (response.data?.status === 429) {
            if (handleEffects && shouldWarnOnThrottle(response.config)) {
                showThrottleWarning(response.data.message);
            }
        }
        else if (response.status === 403 || response.data?.status === 403) {
            if (isLoginRequest(response.config)) {
                if (handleEffects) showLoginAuthError(response);
                return Promise.reject(response);
            }
            if (handleEffects) notifyForbidden(response.config);
        }
        else if (handleEffects && response.data?.status !== 200
                 && !response.config?.suppressBusinessErrorToast) {
            if (!_.isEmpty(response.data.message)) {
                message.error(response.data.message);
            }
        }
        return response;
    },
    error => {
        if (axios.isCancel?.(error) || error.code === 'ERR_CANCELED') {
            return Promise.reject(error);
        }
        sanitizeResponseError(error.response);
        if (typeof error.message === 'string') {
            error.message = sanitizePublicError(error.message);
        }
        const handleEffects = shouldHandleResponseEffects(error.config);
        if (isUnauthorizedError(error)) {
            handleUnauthorizedResponse(error.response, error.config);
            return Promise.reject(error);
        }
        if (error.response?.status === 429
            || error.response?.data?.status === 429) {
            if (handleEffects && shouldWarnOnThrottle(error.config)) {
                showThrottleWarning(error.response?.data?.message);
            }
            return error.response;
        }
        if (error.response?.status === 403
            || error.response?.data?.status === 403) {
            if (isLoginRequest(error.config)) {
                if (handleEffects) showLoginAuthError(error.response);
                return Promise.reject(error);
            }
            if (handleEffects) notifyForbidden(error.config);
            return Promise.reject(error);
        }
        if (handleEffects && !error.config?.suppressBusinessErrorToast) {
            const res = error.response?.data;
            showRequestError(res);
        }
        if (error.response) {
            // Keep legacy form callers settled while the server returns real HTTP errors.
            return error.response;
        }
        return Promise.reject(error);
    }
);

const request = {};

const responseData = (response, preserveThrottleStatus = false) => {
    const data = response?.data;
    if (data?.status === 401 && shouldHandleResponseEffects(response?.config) && isAuthEnabled()) {
        redirectToLogin();
    }
    // The interceptor owns the warning, even when the server returned no JSON body.
    return preserveThrottleStatus && response?.status === 429 && data?.status !== 429 ? {status: 429} : data;
};

request.get = async (url, params) => {
    const resposne = await instance.get(`${url}`, params);
    return responseData(resposne, params?.preserveThrottleStatus);
};

request.post = async (url, params, config) => {
    const resposne = await instance.post(
        `${url}`,
        params,
        config
    );

    return responseData(resposne, config?.preserveThrottleStatus);
};

request.put = async (url, params, config) => {
    const resposne = await instance.put(
        `${url}`,
        params,
        config
    );

    return responseData(resposne, config?.preserveThrottleStatus);
};

request.delete = async (url, params, config) => {
    const response = await instance.delete(
        `${url}`,
        {...config, params}
    );

    return responseData(response, true);
};

export default request;
