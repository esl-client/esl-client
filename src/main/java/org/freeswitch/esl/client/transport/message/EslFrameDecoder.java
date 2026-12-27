/*
 * Copyright 2010 david varnes.
 *
 * Licensed under the Apache License, version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at:
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.freeswitch.esl.client.transport.message;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.CorruptedFrameException;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.codec.ReplayingDecoder;
import io.netty.handler.codec.TooLongFrameException;
import org.freeswitch.esl.client.transport.HeaderParser;
import org.freeswitch.esl.client.transport.message.EslHeaders.Name;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Decodes LF-delimited ESL headers followed by an optional UTF-8 body.
 * Header limits and the outer Content-Length are measured in bytes.
 */
public class EslFrameDecoder extends ReplayingDecoder<EslFrameDecoder.State> {
    static final byte LF = 10;

    protected enum State {
        READ_HEADER,
        READ_BODY
    }

    private final int maxHeaderSize;
    private final boolean treatUnknownHeadersAsBody;
    private EslMessage currentMessage;

    public EslFrameDecoder(int maxHeaderSize) {
        this(maxHeaderSize, false);
    }

    public EslFrameDecoder(int maxHeaderSize, boolean treatUnknownHeadersAsBody) {
        super(State.READ_HEADER);
        if (maxHeaderSize <= 0) {
            throw new IllegalArgumentException("maxHeaderSize must be a positive integer: " + maxHeaderSize);
        }
        this.maxHeaderSize = maxHeaderSize;
        this.treatUnknownHeadersAsBody = treatUnknownHeadersAsBody;
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf buffer, List<Object> out) {
        if (state() == State.READ_HEADER) {
            try {
                if (readHeaders(buffer) > 0) {
                    checkpoint(State.READ_BODY);
                }
            } catch (DecoderException error) {
                // The connection owner closes on protocol errors. Discard the invalid
                // frame so channelInactive cannot decode it again during shutdown.
                currentMessage = null;
                buffer.skipBytes(actualReadableBytes());
                throw error;
            }
        }

        if (state() == State.READ_BODY) {
            // ReplayingDecoder waits for all declared bytes before decoding or
            // modifying the message, even when a UTF-8 character spans reads.
            String body = buffer.readCharSequence(currentMessage.getContentLength(), StandardCharsets.UTF_8).toString();
            addBodyLines(body);
        }
        // Empty replies are complete at the header delimiter, even on an idle socket.
        finishMessage(out);
    }

    private int readHeaders(ByteBuf buffer) {
        if (currentMessage == null) {
            currentMessage = new EslMessage();
        }
        String line;
        while (!(line = readHeaderLine(buffer)).isEmpty()) {
            addHeader(line);
            // Replaying a partial next line must not add this header twice.
            checkpoint();
        }
        return currentMessage.hasContentLength() ? contentLength() : 0;
    }

    private String readHeaderLine(ByteBuf buffer) {
        // Search through the delimiter position. A shorter, unterminated line
        // triggers a replay, while a full search without LF exceeds the limit.
        int limit = maxHeaderSize == Integer.MAX_VALUE ? maxHeaderSize : maxHeaderSize + 1;
        int length = buffer.bytesBefore(limit, LF);
        if (length < 0) {
            throw new TooLongFrameException("ESL header line exceeds " + maxHeaderSize + " bytes");
        }
        String line = buffer.readCharSequence(length, StandardCharsets.UTF_8).toString();
        buffer.skipBytes(1);
        return line;
    }

    private void addHeader(String line) {
        String[] parts = HeaderParser.splitHeader(line);
        Name name = Name.fromLiteral(parts[0]);
        if (name != null) {
            currentMessage.addHeader(name, parts[1]);
        } else if (treatUnknownHeadersAsBody) {
            // Outbound connect replies carry channel data in additional headers.
            currentMessage.addBodyLine(line);
        } else {
            throw new IllegalStateException("Unhandled ESL header [" + parts[0] + ']');
        }
    }

    private int contentLength() {
        String value = currentMessage.getHeaderValue(Name.CONTENT_LENGTH);
        for (int i = 0; i < value.length(); i++) {
            char digit = value.charAt(i);
            if (digit < '0' || digit > '9') {
                throw new CorruptedFrameException("Invalid ESL Content-Length");
            }
        }
        try {
            return currentMessage.getContentLength();
        } catch (NumberFormatException e) {
            throw new CorruptedFrameException("Empty or overflowing ESL Content-Length", e);
        }
    }

    private void addBodyLines(String body) {
        int start = 0;
        int end;
        while ((end = body.indexOf(LF, start)) >= 0) {
            currentMessage.addBodyLine(body.substring(start, end));
            start = end + 1;
        }
        // Preserve empty lines, but a final LF does not create an extra line.
        if (start < body.length()) {
            currentMessage.addBodyLine(body.substring(start));
        }
    }

    private void finishMessage(List<Object> out) {
        out.add(currentMessage);
        currentMessage = null;
        checkpoint(State.READ_HEADER);
    }
}
