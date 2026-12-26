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
package org.conductoross.conductor.core.storage;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class AttachmentDispositionTest {

    @Test
    public void anAsciiNameIsSentInBothForms() {
        assertEquals(
                "attachment; filename=\"report.pdf\"; filename*=UTF-8''report.pdf",
                AttachmentDisposition.of("report.pdf"));
    }

    @Test
    public void quotesAndSpacesAreEscaped() {
        assertEquals(
                "attachment; filename=\"q\\\"1 a.pdf\"; filename*=UTF-8''q%221%20a.pdf",
                AttachmentDisposition.of("q\"1 a.pdf"));
    }

    @Test
    public void aNonAsciiNameIsPercentEncodedWithAnAsciiFallback() {
        assertEquals(
                "attachment; filename=\"__.pdf\"; filename*=UTF-8''%E6%8A%A5%E5%91%8A.pdf",
                AttachmentDisposition.of("报告.pdf"));
    }

    @Test
    public void aControlCharacterCannotEndTheHeader() {
        assertEquals(
                "attachment; filename=\"a__b.txt\"; filename*=UTF-8''a%0D%0Ab.txt",
                AttachmentDisposition.of("a\r\nb.txt"));
    }

    @Test
    public void noNameGivesNoHeader() {
        assertNull(AttachmentDisposition.of(null));
        assertNull(AttachmentDisposition.of(" "));
    }
}
