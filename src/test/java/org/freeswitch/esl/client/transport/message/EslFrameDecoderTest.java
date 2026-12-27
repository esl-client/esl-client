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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.CorruptedFrameException;
import io.netty.handler.codec.TooLongFrameException;
import org.freeswitch.esl.client.transport.event.EslEvent;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


public class EslFrameDecoderTest
{
    private final Logger log = LoggerFactory.getLogger( this.getClass() );
    
    private EmbeddedChannel embedder;

    @Before
    public void setupTest()
    {
        embedder = new EmbeddedChannel(new EslFrameDecoder(64));
    }

    @After
    public void tearDown() {
        embedder.finishAndReleaseAll();
    }

    private static String frame(String type, String body) {
        return "Content-Type: " + type + "\nContent-Length: " + body.getBytes(UTF_8).length + "\n\n" + body;
    }

    @Test
    public void zeroLengthReplyIsDeliveredWithoutAnotherReadOrClose() {
        assertTrue(embedder.writeInbound(Unpooled.copiedBuffer(frame("api/response", ""), UTF_8)));
        EslMessage reply = embedder.readInbound();
        assertTrue(reply.hasContentLength());
        assertEquals(Integer.valueOf(0), reply.getContentLength());
        assertTrue(reply.getBodyLines().isEmpty());
        assertNull(embedder.readInbound());
        assertTrue(embedder.isActive());
    }

    @Test
    public void adjacentEmptyAndMultibyteRepliesKeepTheirFrameBoundaries() {
        String empty = frame("api/response", "");
        String body = "\u64CD\u4F5C\u6210\u529F";
        String text = frame("api/response", body);
        embedder.writeInbound(Unpooled.copiedBuffer(empty + empty + text + empty, UTF_8));
        for (int length : new int[]{0, 0, 12, 0}) {
            EslMessage message = embedder.readInbound();
            assertNotNull(message);
            assertEquals(Integer.valueOf(length), message.getContentLength());
            assertEquals(length == 0 ? Collections.emptyList() : Collections.singletonList(body), message.getBodyLines());
        }
        assertNull(embedder.readInbound());
    }

    @Test
    public void invalidLengthIsRejectedAsSoonAsHeadersArrive() {
        for (String length : new String[]{"-1", "12x", "2147483648", ""}) {
            EmbeddedChannel channel = new EmbeddedChannel(new EslFrameDecoder(64));
            try {
                String headers = "Content-Type: api/response\nContent-Length: " + length + "\n\n";
                channel.writeInbound(Unpooled.copiedBuffer(headers, UTF_8));
                fail("Accepted invalid Content-Length [" + length + "]");
            } catch (CorruptedFrameException expected) {
                assertNull(channel.readInbound());
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    @Test
    public void invalidLengthDoesNotReplayBufferedDataDuringClose() {
        String invalid = "Content-Type: api/response\nContent-Length: -1\n\n";
        try {
            embedder.writeInbound(Unpooled.copiedBuffer(invalid + "Content-Type: api/response\n\n", UTF_8));
            fail("Accepted invalid length with trailing data");
        } catch (CorruptedFrameException expected) {
            embedder.close().syncUninterruptibly();
            assertNull(embedder.readInbound());
        }
    }

    @Test
    public void utf8HeadersAndBodySurviveOneByteReads() {
        String body = "\u901A\u8BDD A \uD83D\uDE0A";
        byte[] bytes = ("Reply-Text: +OK \u5DF2\u63A5\u542C\n" + frame("command/reply", body)).getBytes(UTF_8);
        for (int i = 0; i < bytes.length; i++) {
            assertEquals(i == bytes.length - 1, embedder.writeInbound(Unpooled.wrappedBuffer(bytes, i, 1)));
        }
        EslMessage message = embedder.readInbound();
        assertEquals("+OK \u5DF2\u63A5\u542C", message.getHeaderValue(EslHeaders.Name.REPLY_TEXT));
        assertEquals(Collections.singletonList(body), message.getBodyLines());
    }

    @Test
    public void preservesEmptyLinesWithoutAddingAnExtraLineAfterFinalLf() {
        String text = frame("api/response", "\n\u7B2C\u4E00\u884C\n\nlast\n\n");
        embedder.writeInbound(Unpooled.copiedBuffer(text, UTF_8));
        EslMessage message = embedder.readInbound();
        assertEquals(Arrays.asList("", "\u7B2C\u4E00\u884C", "", "last", ""), message.getBodyLines());
    }

    @Test
    public void malformedUtf8IsReplacedWithoutConsumingTheNextReply() {
        ByteBuf bytes = Unpooled.buffer();
        bytes.writeCharSequence("Content-Type: api/response\nReply-Text: +OK ", UTF_8);
        bytes.writeByte(0xff);
        bytes.writeCharSequence("\nContent-Length: 2\n\nA", UTF_8);
        bytes.writeByte(0xe4);
        bytes.writeCharSequence(frame("api/response", "\u6B63\u5E38"), UTF_8);
        embedder.writeInbound(bytes);
        EslMessage malformed = embedder.readInbound();
        EslMessage valid = embedder.readInbound();
        assertEquals("+OK \uFFFD", malformed.getHeaderValue(EslHeaders.Name.REPLY_TEXT));
        assertEquals(Collections.singletonList("A\uFFFD"), malformed.getBodyLines());
        assertEquals(Collections.singletonList("\u6B63\u5E38"), valid.getBodyLines());
    }

    @Test
    public void backgroundJobDecodesEscapedHeadersAndRawUtf8BodySeparately() {
        String result = "+OK \u5DF2\u5B8C\u6210";
        String event = "Event-Name: BACKGROUND_JOB\nJob-UUID: task-1\nJob-Command-Arg: %E4%B8%AD%E6%96%87\n"
                + "Content-Length: " + result.getBytes(UTF_8).length + "\n\n" + result;
        embedder.writeInbound(Unpooled.copiedBuffer(frame("text/event-plain", event), UTF_8));
        EslMessage message = embedder.readInbound();
        EslEvent job = new EslEvent(message);
        assertEquals("BACKGROUND_JOB", job.getEventName());
        assertEquals("\u4E2D\u6587", job.getEventHeaders().get("Job-Command-Arg"));
        assertEquals(Collections.singletonList(result), job.getEventBodyLines());
    }

    @Test
    public void outboundUnknownHeadersStillBecomeEventHeaders() {
        EmbeddedChannel outbound = new EmbeddedChannel(new EslFrameDecoder(64, true));
        try {
            String reply = "Content-Type: command/reply\nCaller-Caller-ID-Name: \u5F20\u4E09\nContent-Length: 0\n\n";
            assertTrue(outbound.writeInbound(Unpooled.copiedBuffer(reply, UTF_8)));
            EslMessage message = outbound.readInbound();
            assertEquals("\u5F20\u4E09", new EslEvent(message, true).getEventHeaders().get("Caller-Caller-ID-Name"));
        } finally {
            outbound.finishAndReleaseAll();
        }
    }

    @Test
    public void headerLimitCountsUtf8BytesExcludingLf() {
        String header = "Reply-Text: " + String.join("", Collections.nCopies(17, "\u4E2D")) + "X";
        assertEquals(64, header.getBytes(UTF_8).length);
        String prefix = "Content-Type: command/reply\n";
        embedder.writeInbound(Unpooled.copiedBuffer(prefix + header + "\n\n", UTF_8));
        assertNotNull(embedder.readInbound());
        try {
            embedder.writeInbound(Unpooled.copiedBuffer(prefix + header + "Y\n\n", UTF_8));
            fail("Accepted a 65-byte header");
        } catch (TooLongFrameException expected) {
            assertNull(embedder.readInbound());
        }
    }
    
    @Test
    public void simpleMessage() throws Exception
    {
        List<String> inputLines = new ArrayList<>();
        inputLines.add( "Content-Type: command/reply" );
        inputLines.add( "Reply-Text: +OK event listener enabled plain" );
        inputLines.add( "" );
        
        embedder.writeInbound(createInputBuffer(inputLines, true));
        
        EslMessage result = (EslMessage) embedder.readInbound();
        
        assertNotNull( result );
        assertEquals( 2, result.getHeaders().size() );
        assertFalse( result.hasContentLength() );
    }
    
    @Test
    public void simpleMessageWithContent() throws Exception
    {
        List<String> inputLines = new ArrayList<>();
        inputLines.add( "Content-Type: api/response" );
        inputLines.add( "Content-Length: 694" );
        inputLines.add( "" );
        inputLines.add( "=================================================================================================" );
        inputLines.add( "                     Name     Type                               Data  State" );
        inputLines.add( "                 internal  profile   sip:mod_sofia@192.168.1.1:5060        RUNNING (0)" );
        inputLines.add( "                 external  profile   sip:mod_sofia@yyy.yyy.yyy.yyy:5080    RUNNING (0)" );
        inputLines.add( "                    iinet  gateway   sip:02xxxxxxxx@sip.nsw.iinet.net.au   REGED" );
        inputLines.add( "                   clinic  profile   sip:mod_sofia@yyy.yyy.yyy.yyy:5070    RUNNING (0)" );
        inputLines.add( "              192.168.1.1  alias                             internal  ALIASED" );
        inputLines.add( "=================================================================================================" );
        
        embedder.writeInbound(createInputBuffer(inputLines, true));
        
        EslMessage result = (EslMessage) embedder.readInbound();
        
        assertNotNull( result );
        assertEquals( 2, result.getHeaders().size() );
        assertTrue( result.hasContentLength() );
        assertEquals( 8, result.getBodyLines().size() );
    }
    
    @Test
    public void eventWithSecondContentLength()
    {
        List<String> inputLines = new ArrayList<>();
        inputLines.add( "Content-Length: 582" );
        inputLines.add( "Content-Type: text/event-plain" );
        inputLines.add( "" );
        inputLines.add( "Job-UUID: 7f4db78a-17d7-11dd-b7a0-db4edd065621" );
        inputLines.add( "Job-Command: originate" );
        inputLines.add( "Job-Command-Arg: sofia/default/1005%20'%26park'" );
        inputLines.add( "Event-Name: BACKGROUND_JOB" );
        inputLines.add( "Core-UUID: 42bdf272-16e6-11dd-b7a0-db4edd065621" );
        inputLines.add( "FreeSWITCH-Hostname: ser" );
        inputLines.add( "FreeSWITCH-IPv4: 192.168.1.104" );
        inputLines.add( "FreeSWITCH-IPv6: 127.0.0.1" );
        inputLines.add( "Event-Date-Local: 2008-05-02%2007%3A37%3A03" );
        inputLines.add( "Event-Date-GMT: Thu,%2001%20May%202008%2023%3A37%3A03%20GMT" );
        inputLines.add( "Event-Date-timestamp: 1209685023894968" );
        inputLines.add( "Event-Calling-File: mod_event_socket.c" );
        inputLines.add( "Event-Calling-Function: api_exec" );
        inputLines.add( "Event-Calling-Line-Number: 609" );
        inputLines.add( "Content-Length: 41" );
        inputLines.add( "" );
        inputLines.add( "+OK 7f4de4bc-17d7-11dd-b7a0-db4edd065621" );
        
        embedder.writeInbound(createInputBuffer(inputLines, false));

        /*
         *  NB .. there is no trailing '\n' in this event  
         */
        
        EslMessage result = (EslMessage) embedder.readInbound();
        
        assertNotNull( result );
        assertEquals( 2, result.getHeaders().size() );
        assertTrue( result.hasContentLength() );
        assertEquals( 17, result.getBodyLines().size() );
    }

    
    private ByteBuf createInputBuffer( List<String> inputLines, boolean terminateLastLine )
    {
        ByteBuf buffer = Unpooled.buffer();
        
        Iterator<String> it = inputLines.iterator();
        while ( it.hasNext() )
        {
            buffer.writeBytes( it.next().getBytes(UTF_8) );
            // only terminate last line if asked
            if ( it.hasNext() || terminateLastLine )
            {
                buffer.writeByte( '\n' );
            }
        }
        
        log.debug( "Created buffer with [{}] bytes", buffer.writerIndex() );
        
        return buffer;
    }
}
