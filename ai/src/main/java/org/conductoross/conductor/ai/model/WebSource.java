/*
 * Copyright 2026 Conductor Authors.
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
package org.conductoross.conductor.ai.model;

/**
 * A web page that a provider's built-in web search returned or cited, as the provider reports it.
 *
 * @param title the page title
 * @param url the page URL
 * @param published when the page was published, in the provider's own words; null when unknown
 * @param snippet the text the answer cites from the page; null when the provider gives none
 */
public record WebSource(String title, String url, String published, String snippet) {

    /** The metadata key the chat models put their sources under. */
    public static final String METADATA_KEY = "web_sources";

    /** This page with the given snippet. */
    public WebSource withSnippet(String snippet) {
        return new WebSource(title, url, published, snippet);
    }
}
