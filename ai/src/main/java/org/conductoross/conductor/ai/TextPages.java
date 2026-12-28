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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.function.IntPredicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * A page's text as numbered lines, read a page at a time, or searched for words. A page is at most
 * {@link #PAGE_CHARS} characters, so that one tool result does not fill an LLM's context.
 */
final class TextPages {

    static final int PAGE_CHARS = 8000;
    static final int FIND_CONTEXT_LINES = 2;

    /** Any Unicode space separates words, including the ideographic space U+3000. */
    private static final Pattern WORD_BREAK = Pattern.compile("(?U)\\s+");

    private TextPages() {}

    /** A line of the text, or a piece of a longer line; cut is true when the next piece goes on. */
    record Piece(String text, boolean cut) {}

    /** The text to return, and the line to read on from, or 0 when nothing is left. */
    record Part(String text, int nextOffset) {}

    /**
     * The lines of the text, with any line longer than a page cut into pieces. JSON and minified
     * text often come as one line, which would otherwise be returned whole.
     */
    static List<Piece> pieces(String text) {
        return text.lines().flatMap(TextPages::cut).toList();
    }

    private static Stream<Piece> cut(String line) {
        List<Piece> pieces = new ArrayList<>();
        int start = 0;
        while (line.length() - start > PAGE_CHARS) {
            int end = start + PAGE_CHARS;
            if (Character.isHighSurrogate(line.charAt(end - 1))) {
                end--; // keep a surrogate pair together
            }
            pieces.add(new Piece(line.substring(start, end), true));
            start = end;
        }
        pieces.add(new Piece(line.substring(start), false));
        return pieces.stream();
    }

    /** The lines from line *first* on that fit in a page. */
    static Part page(List<Piece> pieces, int first) {
        StringBuilder text = new StringBuilder();
        int next = first;
        while (next <= pieces.size()) {
            String line = pieces.get(next - 1).text();
            // The first line always fits, as pieces are at most PAGE_CHARS long.
            if (!text.isEmpty() && text.length() + line.length() + 1 > PAGE_CHARS) {
                break;
            }
            text.append(line).append('\n');
            next++;
        }
        return new Part(text.toString(), next <= pieces.size() ? next : 0);
    }

    /**
     * The numbered lines around each mention of *find*, from line *first* on. Lines with all the
     * words are preferred; without any, lines with one of them are returned.
     */
    static Part passages(List<Piece> pieces, String find, int first) {
        String[] words = WORD_BREAK.split(find.strip().toLowerCase(Locale.ROOT));
        int reach = Arrays.stream(words).mapToInt(w -> w.length() - 1).max().orElse(0);
        List<Integer> hits =
                matching(
                        pieces,
                        first,
                        i -> Arrays.stream(words).allMatch(searchText(pieces, i, reach)::contains));
        if (hits.isEmpty()) {
            hits =
                    matching(
                            pieces,
                            first,
                            i ->
                                    Arrays.stream(words)
                                            .anyMatch(searchText(pieces, i, reach)::contains));
        }
        if (hits.isEmpty()) {
            String from = first > 1 ? " from line " + first + " on" : "";
            return new Part("(no line" + from + " mentions '" + find + "')", 0);
        }
        return withContext(pieces, hits, first);
    }

    private static List<Integer> matching(List<Piece> pieces, int first, IntPredicate test) {
        return IntStream.range(first - 1, pieces.size()).filter(test).boxed().toList();
    }

    /**
     * The hits that fit in a page, then the lines around them, nearest first, while they fit.
     * Context first would let long lines before a hit fill the page without the hit.
     */
    private static Part withContext(List<Piece> pieces, List<Integer> hits, int first) {
        TreeSet<Integer> keep = new TreeSet<>();
        int size = 0;
        int nextOffset = 0;
        for (int i : hits) {
            // The first hit is always kept; the caller reads on from the first hit left out.
            if (!keep.isEmpty() && size + numberedLength(pieces, i) > PAGE_CHARS) {
                nextOffset = i + 1;
                break;
            }
            keep.add(i);
            size += numberedLength(pieces, i);
        }
        for (int j : nearestFirst(keep)) {
            if (j < first - 1 || j >= pieces.size() || keep.contains(j)) {
                continue; // outside the part asked for, or already kept
            }
            int length = numberedLength(pieces, j);
            if (size + length <= PAGE_CHARS) {
                keep.add(j);
                size += length;
            }
        }
        String text =
                keep.stream()
                        .map(j -> (j + 1) + ": " + pieces.get(j).text() + "\n")
                        .collect(Collectors.joining());
        return new Part(text, nextOffset);
    }

    /**
     * The lines around the hits, nearest first: one line before and after every hit, then two, up
     * to {@code FIND_CONTEXT_LINES}. A line can appear more than once; the caller keeps it once.
     */
    private static List<Integer> nearestFirst(Collection<Integer> hits) {
        return IntStream.rangeClosed(1, FIND_CONTEXT_LINES)
                .boxed()
                .flatMap(d -> hits.stream().flatMap(i -> Stream.of(i - d, i + d)))
                .toList();
    }

    /** The length of line i as passages writes it: "n: text" and a newline. */
    private static int numberedLength(List<Piece> pieces, int i) {
        return String.valueOf(i + 1).length() + 2 + pieces.get(i).text().length() + 1;
    }

    /**
     * The lowercase text of piece i to search in. A piece that a cut ends takes the start of the
     * next piece too, so that a word across the cut is found.
     */
    private static String searchText(List<Piece> pieces, int i, int reach) {
        Piece piece = pieces.get(i);
        String text = piece.text();
        if (piece.cut() && i + 1 < pieces.size() && reach > 0) {
            String next = pieces.get(i + 1).text();
            text += next.substring(0, Math.min(reach, next.length()));
        }
        return text.toLowerCase(Locale.ROOT);
    }
}
