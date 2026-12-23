/****************************************************************
 * Licensed to the Apache Software Foundation (ASF) under one   *
 * or more contributor license agreements.  See the NOTICE file *
 * distributed with this work for additional information        *
 * regarding copyright ownership.  The ASF licenses this file   *
 * to you under the Apache License, Version 2.0 (the            *
 * "License"); you may not use this file except in compliance   *
 * with the License.  You may obtain a copy of the License at   *
 *                                                              *
 *   http://www.apache.org/licenses/LICENSE-2.0                 *
 *                                                              *
 * Unless required by applicable law or agreed to in writing,   *
 * software distributed under the License is distributed on an  *
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY       *
 * KIND, either express or implied.  See the License for the    *
 * specific language governing permissions and limitations      *
 * under the License.                                           *
 ****************************************************************/
package org.apache.james.transport.mailets.jsieve;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UnsupportedEncodingException;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.util.Collection;
import java.util.List;

import org.apache.commons.io.IOUtils;
import org.apache.james.mime4j.MimeException;
import org.apache.james.mime4j.io.MaxHeaderLengthLimitException;
import org.apache.james.mime4j.stream.EntityState;
import org.apache.james.mime4j.stream.MimeConfig;
import org.apache.james.mime4j.stream.MimeTokenStream;
import org.apache.jsieve.comparators.AsciiCasemap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableList;

/**
 * Tells whether any phrase of a Sieve key list (RFC 5228 section 2.7.1) is contained in a message, compared with
 * i;ascii-casemap. The message is read once, whatever the number of phrases, and is not held in memory.
 */
class BodyMatcher {
    private static final Logger LOGGER = LoggerFactory.getLogger(BodyMatcher.class);
    private static final int MIN_CHUNK_SIZE = 8192;
    private static final AsciiCasemap ASCII_CASEMAP = new AsciiCasemap();

    private final List<String> phrases;
    private final int longestPhrase;

    BodyMatcher(List<String> phrases) {
        this.phrases = ImmutableList.copyOf(phrases);
        this.longestPhrase = phrases.stream().mapToInt(String::length).max().orElse(0);
    }

    /**
     * Searches the content as it is, MIME structure and encodings included.
     */
    boolean matchesRaw(InputStream content) throws IOException {
        return hasEmptyPhrase() || matches(new InputStreamReader(content));
    }

    /**
     * Searches the decoded parts of the given content types. A match never spans two parts.
     */
    boolean matchesParts(InputStream message, Collection<String> contentTypes) throws IOException, MimeException {
        if (hasEmptyPhrase()) {
            return true;
        }
        // Body lines are not bounded, but header fields are
        MimeTokenStream parser = new MimeTokenStream(MimeConfig.custom()
            .setMaxLineLen(-1)
            .setMaxHeaderLen(MimeConfig.PERMISSIVE.getMaxHeaderLen())
            .build());
        try {
            parser.parse(message);
            for (EntityState state = parser.next(); state != EntityState.T_END_OF_STREAM; state = parser.next()) {
                if (isBody(state) && contentTypes.contains(parser.getBodyDescriptor().getMimeType()) && matchesBody(parser)) {
                    return true;
                }
            }
        } catch (IllegalCharsetNameException | UnsupportedCharsetException | IllegalStateException | MaxHeaderLengthLimitException e) {
            LOGGER.warn("Cannot read MIME body, ending the search", e);
        }
        return false;
    }

    private boolean isBody(EntityState state) {
        return state == EntityState.T_BODY || state == EntityState.T_PREAMBLE || state == EntityState.T_EPILOGUE;
    }

    private boolean matchesBody(MimeTokenStream parser) throws IOException {
        try (Reader reader = bodyReader(parser)) {
            return matches(reader);
        }
    }

    private Reader bodyReader(MimeTokenStream parser) {
        try {
            return parser.getReader();
        } catch (UnsupportedEncodingException e) {
            LOGGER.debug("Unknown body charset, read as US-ASCII", e);
            return new InputStreamReader(parser.getDecodedInputStream(), StandardCharsets.US_ASCII);
        }
    }

    private boolean hasEmptyPhrase() {
        return phrases.stream().anyMatch(String::isEmpty);
    }

    private boolean matches(Reader reader) throws IOException {
        // The end of each chunk is searched again with the next one, for the phrases spanning both
        int overlap = longestPhrase;
        char[] window = new char[overlap + Math.max(MIN_CHUNK_SIZE, longestPhrase)];
        int kept = 0;
        int read;
        while ((read = IOUtils.read(reader, window, kept, window.length - kept)) > 0) {
            int length = kept + read;
            String text = new String(window, 0, length);
            if (phrases.stream().anyMatch(phrase -> ASCII_CASEMAP.contains(text, phrase))) {
                return true;
            }
            kept = Math.min(overlap, length);
            System.arraycopy(window, length - kept, window, 0, kept);
        }
        return false;
    }
}
