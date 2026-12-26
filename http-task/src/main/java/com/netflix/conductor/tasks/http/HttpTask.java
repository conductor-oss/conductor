/*
 * Copyright 2022 Conductor Authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 * <p>
 * http://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */
package com.netflix.conductor.tasks.http;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask;
import com.netflix.conductor.core.utils.Utils;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.tasks.http.providers.RestTemplateProvider;

import com.fasterxml.jackson.annotation.JsonSetter;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static com.netflix.conductor.common.metadata.tasks.TaskType.TASK_TYPE_HTTP;

/** Task that enables calling another HTTP endpoint as part of its execution */
@Component(TASK_TYPE_HTTP)
public class HttpTask extends WorkflowSystemTask {

    private static final Logger LOGGER = LoggerFactory.getLogger(HttpTask.class);

    public static final String REQUEST_PARAMETER_NAME = "http_request";

    static final String MISSING_REQUEST =
            "Missing HTTP request. Task input MUST have a '"
                    + REQUEST_PARAMETER_NAME
                    + "' key with HttpTask.Input as value OR provide the input parameters directly. See documentation for HttpTask for required input parameters";

    private final TypeReference<Map<String, Object>> mapOfObj =
            new TypeReference<Map<String, Object>>() {};
    private final TypeReference<List<Object>> listOfObj = new TypeReference<List<Object>>() {};
    protected ObjectMapper objectMapper;
    protected RestTemplateProvider restTemplateProvider;
    private final String requestParameter;
    private final SsrfProtectionSettings ssrfProtectionSettings;

    @Autowired
    public HttpTask(
            RestTemplateProvider restTemplateProvider,
            ObjectMapper objectMapper,
            @Value("${conductor.tasks.http.ssrf-protection.enabled:true}")
                    boolean ssrfProtectionEnabled,
            @Value("${conductor.tasks.http.ssrf-protection.allowed-hosts:}")
                    String ssrfAllowedHostsCsv,
            @Value("${conductor.ai.outbound.allow-private-networks:false}")
                    boolean allowPrivateAiOrigins,
            @Value("${conductor.ai.outbound.allowed-origins:}") String allowedAiOriginsCsv,
            Environment environment) {
        this(
                TASK_TYPE_HTTP,
                restTemplateProvider,
                objectMapper,
                new SsrfProtectionSettings(
                        ssrfProtectionEnabled,
                        ssrfAllowedHostsCsv,
                        allowPrivateAiOrigins,
                        allowedAiOriginsCsv,
                        SsrfProtectionSettings.resolveAllowedAiOrigins(environment)));
    }

    /**
     * Preserves the direct-construction API for callers that provide a comma-separated AI origin
     * list themselves. Spring uses the binder-aware constructor above so indexed properties work
     * too.
     */
    public HttpTask(
            RestTemplateProvider restTemplateProvider,
            ObjectMapper objectMapper,
            boolean ssrfProtectionEnabled,
            String ssrfAllowedHostsCsv,
            boolean allowPrivateAiOrigins,
            String allowedAiOriginsCsv) {
        this(
                TASK_TYPE_HTTP,
                restTemplateProvider,
                objectMapper,
                new SsrfProtectionSettings(
                        ssrfProtectionEnabled,
                        ssrfAllowedHostsCsv,
                        allowPrivateAiOrigins,
                        allowedAiOriginsCsv));
    }

    public HttpTask(
            RestTemplateProvider restTemplateProvider,
            ObjectMapper objectMapper,
            @Value("${conductor.tasks.http.ssrf-protection.enabled:true}")
                    boolean ssrfProtectionEnabled,
            @Value("${conductor.tasks.http.ssrf-protection.allowed-hosts:}")
                    String ssrfAllowedHostsCsv) {
        this(
                TASK_TYPE_HTTP,
                restTemplateProvider,
                objectMapper,
                SsrfProtectionSettings.withDirectAllowlist(
                        ssrfProtectionEnabled, ssrfAllowedHostsCsv));
    }

    public HttpTask(RestTemplateProvider restTemplateProvider, ObjectMapper objectMapper) {
        this(TASK_TYPE_HTTP, restTemplateProvider, objectMapper, SsrfProtectionSettings.defaults());
    }

    public HttpTask(
            String name, RestTemplateProvider restTemplateProvider, ObjectMapper objectMapper) {
        this(name, restTemplateProvider, objectMapper, SsrfProtectionSettings.defaults());
    }

    /** Test-visible: lets a test enable/disable the SSRF guard or allowlist a target host. */
    HttpTask(
            String name,
            RestTemplateProvider restTemplateProvider,
            ObjectMapper objectMapper,
            boolean ssrfProtectionEnabled,
            Set<String> ssrfAllowedHosts) {
        this(
                name,
                restTemplateProvider,
                objectMapper,
                new SsrfProtectionSettings(ssrfProtectionEnabled, ssrfAllowedHosts));
    }

    HttpTask(
            String name,
            RestTemplateProvider restTemplateProvider,
            ObjectMapper objectMapper,
            SsrfProtectionSettings ssrfProtectionSettings) {
        super(name);
        this.restTemplateProvider = restTemplateProvider;
        this.objectMapper = objectMapper;
        this.requestParameter = REQUEST_PARAMETER_NAME;
        this.ssrfProtectionSettings = ssrfProtectionSettings;
        LOGGER.info("{} initialized...", getTaskType());
    }

    @Override
    public void start(WorkflowModel workflow, TaskModel task, WorkflowExecutor executor) {
        Object request = task.getInputData().get(requestParameter);
        if (request == null) {
            request = task.getInputData();
        }
        task.setWorkerId(Utils.getServerId());

        Input input = objectMapper.convertValue(request, Input.class);
        if (input.getUri() == null) {
            String reason =
                    "Missing HTTP URI.  See documentation for HttpTask for required input parameters";
            task.setReasonForIncompletion(reason);
            task.setStatus(TaskModel.Status.FAILED);
            return;
        }

        if (input.getMethod() == null) {
            String reason = "No HTTP method specified";
            task.setReasonForIncompletion(reason);
            task.setStatus(TaskModel.Status.FAILED);
            return;
        }

        try {
            HttpResponse response = httpCall(input);
            LOGGER.debug(
                    "Response: {}, {}, task:{}",
                    response.statusCode,
                    response.body,
                    task.getTaskId());
            if (response.statusCode > 199 && response.statusCode < 300) {
                if (isAsyncComplete(task)) {
                    task.setStatus(TaskModel.Status.IN_PROGRESS);
                } else {
                    task.setStatus(TaskModel.Status.COMPLETED);
                }
            } else {
                if (response.body != null) {
                    task.setReasonForIncompletion(response.body.toString());
                } else {
                    task.setReasonForIncompletion("No response from the remote service");
                }
                task.setStatus(TaskModel.Status.FAILED);
            }
            //noinspection ConstantConditions
            if (response != null) {
                task.addOutput("response", response.asMap());
            }

        } catch (Exception e) {
            LOGGER.error(
                    "Failed to invoke {} task: {} - uri: {}, vipAddress: {} in workflow: {}",
                    getTaskType(),
                    task.getTaskId(),
                    input.getUri(),
                    input.getVipAddress(),
                    task.getWorkflowInstanceId(),
                    e);
            task.setStatus(TaskModel.Status.FAILED);
            task.setReasonForIncompletion(
                    "Failed to invoke " + getTaskType() + " task due to: " + e);
            task.addOutput("response", e.toString());
        }
    }

    /**
     * @param input HTTP Request
     * @return Response of the http call
     * @throws Exception If there was an error making http call Note: protected access is so that
     *     tasks extended from this task can re-use this to make http calls
     */
    protected HttpResponse httpCall(Input input) throws Exception {
        RestTemplate restTemplate = restTemplateProvider.getRestTemplate(input);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.valueOf(input.getContentType()));
        headers.setAccept(
                input.getAcceptList().stream()
                        .map(MediaType::valueOf)
                        .collect(Collectors.toList()));

        input.headers.forEach(
                (key, value) -> {
                    if (value != null) {
                        headers.add(key, value.toString());
                    }
                });

        HttpEntity<Object> request = new HttpEntity<>(input.getBody(), headers);

        HttpResponse response = new HttpResponse();
        try {
            URI uri = toUri(input.getUri());
            rejectInternalTarget(uri);
            ResponseEntity<String> responseEntity =
                    restTemplate.exchange(
                            uri, HttpMethod.valueOf(input.getMethod()), request, String.class);
            if (responseEntity.getStatusCode().is2xxSuccessful() && responseEntity.hasBody()) {
                response.body = extractBody(responseEntity.getBody());
            }

            response.statusCode = responseEntity.getStatusCode().value();
            response.reasonPhrase =
                    HttpStatus.valueOf(responseEntity.getStatusCode().value()).getReasonPhrase();
            response.headers = responseEntity.getHeaders().asMultiValueMap();
            return response;
        } catch (RestClientException ex) {
            LOGGER.error(
                    String.format(
                            "Got unexpected http response - uri: %s, vipAddress: %s",
                            input.getUri(), input.getVipAddress()),
                    ex);
            String reason = ex.getLocalizedMessage();
            LOGGER.error(reason, ex);
            throw new Exception(reason);
        }
    }

    /**
     * The URI to call. A URI the caller already encoded, one whose every character is allowed where
     * it is or is a {@code %XX} escape, is sent as written, so its escapes are not encoded a second
     * time. Any other is encoded here, as before, with a {@code {...}} taken as text: a URI given
     * to the task is never a template to expand, so a query such as {@code {service="checkout"}}
     * (Loki, Prometheus) is sent instead of failing with "Not enough variable values available".
     */
    static URI toUri(String uri) {
        try {
            return UriComponentsBuilder.fromUriString(uri).build(true).toUri();
        } catch (IllegalArgumentException notEncoded) {
            return UriComponentsBuilder.fromUriString(uri).build().encode().toUri();
        }
    }

    /**
     * Rejects a target that resolves to a loopback, link-local (including the 169.254.169.254 /
     * fd00:ec2::254 cloud metadata addresses), site-local, any-local, multicast or IPv6
     * unique-local address, unless its host is in the configured allowlist. The host is resolved
     * once and every returned address is checked, so a DNS record with both a public and an
     * internal answer cannot slip a request past the guard. Validates the same URI that is about to
     * be dialed (post brace/encoding handling in {@link #toUri}), not the raw input string.
     */
    private void rejectInternalTarget(URI uri) {
        ssrfProtectionSettings.rejectInternalTarget(uri);
    }

    private Object extractBody(String responseBody) {
        try {
            JsonNode node = objectMapper.readTree(responseBody);
            if (node.isArray()) {
                return objectMapper.convertValue(node, listOfObj);
            } else if (node.isObject()) {
                return objectMapper.convertValue(node, mapOfObj);
            } else if (node.isNumber()) {
                return objectMapper.convertValue(node, Double.class);
            } else {
                return node.asText();
            }
        } catch (JacksonException jpe) {
            LOGGER.error("Error extracting response body", jpe);
            return responseBody;
        }
    }

    @Override
    public boolean execute(WorkflowModel workflow, TaskModel task, WorkflowExecutor executor) {
        return false;
    }

    @Override
    public void cancel(WorkflowModel workflow, TaskModel task, WorkflowExecutor executor) {
        task.setStatus(TaskModel.Status.CANCELED);
    }

    @Override
    public boolean isAsync() {
        return true;
    }

    public static class HttpResponse {

        public Object body;
        public MultiValueMap<String, String> headers;
        public int statusCode;
        public String reasonPhrase;

        @Override
        public String toString() {
            return "HttpResponse [body="
                    + body
                    + ", headers="
                    + headers
                    + ", statusCode="
                    + statusCode
                    + ", reasonPhrase="
                    + reasonPhrase
                    + "]";
        }

        public Map<String, Object> asMap() {
            Map<String, Object> map = new HashMap<>();
            map.put("body", body);
            map.put("headers", headers);
            map.put("statusCode", statusCode);
            map.put("reasonPhrase", reasonPhrase);
            return map;
        }
    }

    public static class Input {

        private String method; // PUT, POST, GET, DELETE, OPTIONS, HEAD
        private String vipAddress;
        private String appName;
        private Map<String, Object> headers = new HashMap<>();
        private String uri;
        private Object body;
        private List<String> accept =
                new ArrayList<>(Collections.singletonList(MediaType.APPLICATION_JSON_VALUE));
        private String contentType = MediaType.APPLICATION_JSON_VALUE;
        private Integer connectionTimeOut = 3000;
        private Integer readTimeOut = 3000;

        /**
         * @return the method
         */
        public String getMethod() {
            return method;
        }

        /**
         * @param method the method to set
         */
        public void setMethod(String method) {
            this.method = method;
        }

        /**
         * @return the headers
         */
        public Map<String, Object> getHeaders() {
            return headers;
        }

        /**
         * @param headers the headers to set
         */
        public void setHeaders(Map<String, Object> headers) {
            this.headers = headers;
        }

        /**
         * @return the body
         */
        public Object getBody() {
            return body;
        }

        /**
         * @param body the body to set
         */
        public void setBody(Object body) {
            this.body = body;
        }

        /**
         * @return the uri
         */
        public String getUri() {
            return uri;
        }

        /**
         * @param uri the uri to set
         */
        public void setUri(String uri) {
            this.uri = uri;
        }

        /**
         * @return the vipAddress
         */
        public String getVipAddress() {
            return vipAddress;
        }

        /**
         * @param vipAddress the vipAddress to set
         */
        public void setVipAddress(String vipAddress) {
            this.vipAddress = vipAddress;
        }

        /**
         * @return the first accept media type (for backward compatibility)
         */
        public String getAccept() {
            return accept != null && !accept.isEmpty()
                    ? accept.get(0)
                    : MediaType.APPLICATION_JSON_VALUE;
        }

        /**
         * @return the full list of accept media types
         */
        public List<String> getAcceptList() {
            return accept;
        }

        /**
         * @param accept the accept to set — accepts a String or a List of Strings
         */
        @JsonSetter("accept")
        public void setAccept(Object accept) {
            if (accept == null) {
                return;
            }
            if (accept instanceof String) {
                this.accept = Collections.singletonList((String) accept);
            } else if (accept instanceof List) {
                this.accept =
                        ((List<?>) accept)
                                .stream().map(Object::toString).collect(Collectors.toList());
            }
        }

        /**
         * @return the MIME content type to use for the request
         */
        public String getContentType() {
            return contentType;
        }

        /**
         * @param contentType the MIME content type to set
         */
        public void setContentType(String contentType) {
            this.contentType = contentType;
        }

        public String getAppName() {
            return appName;
        }

        public void setAppName(String appName) {
            this.appName = appName;
        }

        /**
         * @return the connectionTimeOut
         */
        public Integer getConnectionTimeOut() {
            return connectionTimeOut;
        }

        /**
         * @return the readTimeOut
         */
        public Integer getReadTimeOut() {
            return readTimeOut;
        }

        public void setConnectionTimeOut(Integer connectionTimeOut) {
            this.connectionTimeOut = connectionTimeOut;
        }

        public void setReadTimeOut(Integer readTimeOut) {
            this.readTimeOut = readTimeOut;
        }
    }
}
