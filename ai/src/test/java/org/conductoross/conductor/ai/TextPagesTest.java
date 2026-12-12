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
package org.conductoross.conductor.ai;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TextPagesTest {

    @Test
    void findReturnsTheMatchEvenWhenTheLinesAroundItAreLong() {
        String json = "{\"a\": \"" + "x".repeat(19_000) + "\", \"revenue\": 5}";
        String fromJson = TextPages.passages(TextPages.pieces(json), "revenue", 1).text();
        String fromParagraphs =
                TextPages.passages(
                                TextPages.pieces(
                                        "p".repeat(5000)
                                                + "\n"
                                                + "q".repeat(5000)
                                                + "\nrevenue grew"),
                                "revenue",
                                1)
                        .text();

        assertTrue(fromJson.contains("\"revenue\": 5"), fromJson);
        assertTrue(fromJson.length() <= TextPages.PAGE_CHARS + 100);
        assertTrue(fromParagraphs.startsWith("2: q"), fromParagraphs);
        assertTrue(fromParagraphs.endsWith("3: revenue grew\n"), fromParagraphs);
    }

    @Test
    void findMatchesAWordAcrossTheCutOfALongLine() {
        String line = "y".repeat(TextPages.PAGE_CHARS - 5) + "revenue" + "z".repeat(100);

        String found = TextPages.passages(TextPages.pieces(line), "revenue", 1).text();

        assertTrue(found.startsWith("1: yyy"), found.substring(0, 40));
    }

    @Test
    void findStaysWithinAPageWhenManyLinesMatch() {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 3000; i++) {
            text.append("hit ").append(i).append('\n');
        }

        String found = TextPages.passages(TextPages.pieces(text.toString()), "hit", 1).text();

        assertTrue(found.length() <= TextPages.PAGE_CHARS, "length " + found.length());
    }

    @Test
    void findGivesTheNextOffsetWhenMoreLinesMatchThanFit() {
        StringBuilder text = new StringBuilder();
        for (int i = 1; i <= 3000; i++) {
            text.append("hit ").append(i).append('\n');
        }
        List<TextPages.Piece> pieces = TextPages.pieces(text.toString());

        TextPages.Part page1 = TextPages.passages(pieces, "hit", 1);
        assertTrue(page1.nextOffset() > 1, "nextOffset " + page1.nextOffset());
        assertFalse(page1.text().contains(page1.nextOffset() + ": hit"));

        TextPages.Part page2 = TextPages.passages(pieces, "hit", page1.nextOffset());
        assertTrue(
                page2.text().startsWith(page1.nextOffset() + ": hit " + page1.nextOffset() + "\n"),
                page2.text().substring(0, 30));
    }

    @Test
    void findStopsBeforeAMatchThatWouldMakeThePageTooLong() {
        String text = "hit " + "a".repeat(7000) + "\nhit " + "b".repeat(7990) + "\n";

        String found = TextPages.passages(TextPages.pieces(text), "hit", 1).text();

        assertTrue(found.startsWith("1: hit a"), found.substring(0, 20));
        assertFalse(found.contains("hit b"));
        assertTrue(found.length() <= TextPages.PAGE_CHARS, "length " + found.length());
    }
}
