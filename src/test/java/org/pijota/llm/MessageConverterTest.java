package org.pijota.llm;

import org.pijota.messages.Message;
import org.pijota.messages.ToolCall;
import org.pijota.util.Util;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.message.VideoContent;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class MessageConverterTest {

    @Test
    void convertsUserMessage() {
        var msgs = List.<Message>of(new Message.User("hello"));
        var result = MessageConverter.toLangChain4j(msgs);
        assertEquals(1, result.size());
        assertTrue(result.get(0) instanceof UserMessage);
        assertEquals("hello", ((UserMessage) result.get(0)).singleText());
    }

    @Test
    void userImageBecomesMultipartUserMessageWhenModalityAllowed() {
        var user = new Message.User("what is this?", List.of(new Message.Attachment("image/png", "QQ==", "x.png")));
        var result = MessageConverter.toLangChain4j(List.<Message>of(user), Set.of(Modality.IMAGE));
        var um = (UserMessage) result.get(0);
        assertEquals(2, um.contents().size(), "text part + image part");
        assertTrue(um.contents().get(0) instanceof TextContent);
        assertTrue(um.contents().get(1) instanceof ImageContent);
    }

    @Test
    void pdfBecomesPdfFileContentWhenAllowed() {
        var user = new Message.User("read this", List.of(new Message.Attachment("application/pdf", "QQ==", "d.pdf")));
        var result = MessageConverter.toLangChain4j(List.<Message>of(user), Set.of(Modality.PDF));
        var um = (UserMessage) result.get(0);
        assertTrue(um.contents().stream().anyMatch(c -> c instanceof PdfFileContent));
    }

    @Test
    void mediaDroppedWithNoteWhenModalityNotAllowed() {
        var user = new Message.User("what is this?", List.of(new Message.Attachment("image/png", "QQ==", "x.png")));
        var result = MessageConverter.toLangChain4j(List.<Message>of(user), Set.of(Modality.TEXT));
        var um = (UserMessage) result.get(0);
        assertTrue(um.contents().stream().noneMatch(c -> c instanceof ImageContent),
                                        "no image sent when the model doesn't accept images");
        assertTrue(um.singleText().contains("omitted"), um.singleText());
    }

    @Test
    void audioAndVideoBecomeTypedContentWhenAllowed() {
        var user = new Message.User("media", List.of(new Message.Attachment("audio/mpeg", "QQ==", "a.mp3"),
                                        new Message.Attachment("video/mp4", "QQ==", "v.mp4")));
        var um = (UserMessage) MessageConverter
                                        .toLangChain4j(List.<Message>of(user), Set.of(Modality.AUDIO, Modality.VIDEO))
                                        .get(0);
        assertTrue(um.contents().stream().anyMatch(c -> c instanceof AudioContent));
        assertTrue(um.contents().stream().anyMatch(c -> c instanceof VideoContent));
    }

    @Test
    void multipleDroppedModalitiesProduceAPluralNote() {
        var user = new Message.User("look", List.of(new Message.Attachment("image/png", "QQ==", "1.png"),
                                        new Message.Attachment("application/pdf", "QQ==", "a.pdf"),
                                        new Message.Attachment("application/pdf", "QQ==", "b.pdf")));
        var um = (UserMessage) MessageConverter.toLangChain4j(List.<Message>of(user), Set.of(Modality.TEXT)).get(0);
        String t = um.singleText();
        assertTrue(t.contains("1 image"), t);
        assertTrue(t.contains("2 pdfs"), t);
        assertTrue(t.contains("omitted"), t);
    }

    @Test
    void allowedModalityKeptWhileDisallowedDroppedWithNote() {
        var user = new Message.User("mix", List.of(new Message.Attachment("image/png", "QQ==", "k.png"),
                                        new Message.Attachment("application/pdf", "QQ==", "d.pdf")));
        var um = (UserMessage) MessageConverter.toLangChain4j(List.<Message>of(user), Set.of(Modality.IMAGE)).get(0);
        assertTrue(um.contents().stream().anyMatch(c -> c instanceof ImageContent), "image kept");
        assertTrue(um.contents().stream().noneMatch(c -> c instanceof PdfFileContent), "pdf dropped");
        assertTrue(um.contents().stream().filter(c -> c instanceof TextContent).map(c -> ((TextContent) c).text())
                                        .anyMatch(s -> s.contains("pdf") && s.contains("omitted")));
    }

    @Test
    void nullAllowedKeepsEveryModality() {
        var user = new Message.User("all", List.of(new Message.Attachment("image/png", "QQ==", "i.png"),
                                        new Message.Attachment("application/pdf", "QQ==", "d.pdf")));
        var um = (UserMessage) MessageConverter.toLangChain4j(List.<Message>of(user), null).get(0); // null = allow all
        assertTrue(um.contents().stream().anyMatch(c -> c instanceof ImageContent));
        assertTrue(um.contents().stream().anyMatch(c -> c instanceof PdfFileContent));
    }

    @Test
    void convertsSystemMessage() {
        var msgs = List.<Message>of(new Message.System("you are a bot"));
        var result = MessageConverter.toLangChain4j(msgs);
        assertEquals(1, result.size());
        assertTrue(result.get(0) instanceof SystemMessage);
        assertEquals("you are a bot", ((SystemMessage) result.get(0)).text());
    }

    @Test
    void convertsAssistantMessageWithoutToolCalls() {
        var msgs = List.<Message>of(new Message.Assistant("response", List.of(), ""));
        var result = MessageConverter.toLangChain4j(msgs);
        assertEquals(1, result.size());
        assertTrue(result.get(0) instanceof AiMessage);
        assertEquals("response", ((AiMessage) result.get(0)).text());
    }

    @Test
    void convertsAssistantWithThinking() {
        var msgs = List.<Message>of(new Message.Assistant("response", List.of(), "thinking..."));
        var result = MessageConverter.toLangChain4j(msgs);
        assertEquals(1, result.size());
        var aiMsg = (AiMessage) result.get(0);
        assertEquals("thinking...", aiMsg.thinking());
    }

    @Test
    void convertsAssistantWithToolCallsAndImmediateResults() {
        var calls = List.of(new ToolCall("call-1", "read", "{\"file\":\"x.txt\"}"));
        var msgs = List.<Message>of(new Message.Assistant("", calls, ""),
                                        new Message.ToolResult("call-1", "read", "contents", false));
        var result = MessageConverter.toLangChain4j(msgs);
        assertEquals(2, result.size());
        var aiMsg = (AiMessage) result.get(0);
        assertFalse(aiMsg.toolExecutionRequests().isEmpty());
        assertEquals("call-1", aiMsg.toolExecutionRequests().get(0).id());
        assertTrue(result.get(1) instanceof ToolExecutionResultMessage);
    }

    @Test
    void assistantWithToolCallsButMissingResultsOmitsBoth() {
        var calls = List.of(new ToolCall("call-1", "read", "{}"));
        var msgs = List.<Message>of(new Message.Assistant("text", calls, ""));
        var result = MessageConverter.toLangChain4j(msgs);
        assertEquals(1, result.size());
        var aiMsg = (AiMessage) result.get(0);
        assertTrue(aiMsg.toolExecutionRequests().isEmpty());
    }

    @Test
    void convertsToolResult() {
        var calls = List.of(new ToolCall("call-1", "read", "{}"));
        var msgs = List.<Message>of(new Message.Assistant("", calls, ""),
                                        new Message.ToolResult("call-1", "read", "content", false));
        var result = MessageConverter.toLangChain4j(msgs);
        var toolMsg = (ToolExecutionResultMessage) result.get(1);
        assertEquals("call-1", toolMsg.id());
        assertEquals("read", toolMsg.toolName());
        assertEquals("content", toolMsg.text());
        assertNull(toolMsg.isError());
    }

    @Test
    void convertsToolResultWithError() {
        var calls = List.of(new ToolCall("call-1", "bash", "{}"));
        var msgs = List.<Message>of(new Message.Assistant("", calls, ""),
                                        new Message.ToolResult("call-1", "bash", "failed", true));
        var result = MessageConverter.toLangChain4j(msgs);
        var toolMsg = (ToolExecutionResultMessage) result.get(1);
        assertEquals(Boolean.TRUE, toolMsg.isError());
    }

    @Test
    void convertsCompactionSummary() {
        var msgs = List.<Message>of(new Message.CompactionSummary("summarized"));
        var result = MessageConverter.toLangChain4j(msgs);
        assertEquals(1, result.size());
        assertTrue(result.get(0) instanceof UserMessage);
        assertTrue(((UserMessage) result.get(0)).singleText().contains("summarized"));
    }

    @Test
    void convertsBranchSummary() {
        var msgs = List.<Message>of(new Message.BranchSummary("branch context"));
        var result = MessageConverter.toLangChain4j(msgs);
        assertEquals(1, result.size());
        var text = ((UserMessage) result.get(0)).singleText();
        assertTrue(text.contains("Branch context"));
        assertTrue(text.contains("branch context"));
    }

    @Test
    void skipsCustomMessages() {
        var msgs = List.<Message>of(new Message.Custom("type", "content"));
        var result = MessageConverter.toLangChain4j(msgs);
        assertTrue(result.isEmpty());
    }

    @Test
    void multipleToolCallsWithCompleteResults() {
        var calls = List.of(new ToolCall("c1", "read", "{}"), new ToolCall("c2", "glob", "{}"));
        var msgs = List.<Message>of(new Message.Assistant("", calls, ""),
                                        new Message.ToolResult("c1", "read", "file", false),
                                        new Message.ToolResult("c2", "glob", "found", false));
        var result = MessageConverter.toLangChain4j(msgs);
        assertEquals(3, result.size());
        var aiMsg = (AiMessage) result.get(0);
        assertEquals(2, aiMsg.toolExecutionRequests().size());
    }

    @Test
    void partialToolResultsDoNotConvertToolCalls() {
        var calls = List.of(new ToolCall("c1", "read", "{}"), new ToolCall("c2", "glob", "{}"));
        var msgs = List.<Message>of(new Message.Assistant("I'll read this", calls, ""),
                                        new Message.ToolResult("c1", "read", "found", false));
        var result = MessageConverter.toLangChain4j(msgs);
        assertEquals(1, result.size());
        var aiMsg = (AiMessage) result.get(0);
        assertTrue(aiMsg.toolExecutionRequests().isEmpty());
    }

    /** An assistant turn that said nothing is not sent: an empty assistant message is a 400 on Anthropic. */
    @Test
    void anAssistantTurnThatSaidNothingIsNotSent() {
        assertTrue(MessageConverter.toLangChain4j(List.<Message>of(new Message.Assistant("", List.of(), "")))
                                        .isEmpty());
        assertTrue(MessageConverter.toLangChain4j(List.<Message>of(new Message.Assistant(null, List.of(), null)))
                                        .isEmpty());
    }

    @Test
    void mixedConversationFlow() {
        var calls = List.of(new ToolCall("c1", "read", "{}"));
        var msgs = List.<Message>of(new Message.User("read file.txt"), new Message.Assistant("", calls, ""),
                                        new Message.ToolResult("c1", "read", "file content", false),
                                        new Message.Assistant("Here is the content", List.of(), ""));
        var result = MessageConverter.toLangChain4j(msgs);

        assertTrue(result.get(0) instanceof UserMessage);
        assertTrue(result.get(1) instanceof AiMessage);
        assertTrue(result.get(2) instanceof ToolExecutionResultMessage);
        assertTrue(result.get(3) instanceof AiMessage);
    }

    @Test
    void nullAssistantContentWithThinkingTreatedAsEmpty() {
        var msgs = List.<Message>of(new Message.Assistant(null, List.of(), "reasoned"));
        var result = MessageConverter.toLangChain4j(msgs);
        var aiMsg = (AiMessage) result.get(0);
        assertEquals("", aiMsg.text());
    }

    /**
     * A model that runs out of output tokens mid-tool-call leaves unterminated JSON. Sending it back is what turned one
     * bad turn into a dead session: the assistant message stays in the history, every later request carries it, and an
     * Anthropic-shaped API answered "Invalid request Error" to all of them.
     *
     * <p>
     * The shape is taken from a real one: a `write` of an HTML page that stopped at the 4096-token ceiling, 9306
     * characters in, in the middle of a CSS rule.
     */
    @Test
    void truncatedToolArgumentsAreNotSentBackToTheProvider() {
        String cutOff = "{\"path\": \"/tmp/index.html\", \"content\": \"<!DOCTYPE html>\\n.answer { font";
        var calls = List.of(new ToolCall("call-1", "write", cutOff));
        var msgs = List.<Message>of(new Message.Assistant("designing the page", calls, ""),
                                        new Message.ToolResult("call-1", "write", "were cut off partway", true));

        var result = MessageConverter.toLangChain4j(msgs);

        var sent = ((AiMessage) result.get(0)).toolExecutionRequests().get(0).arguments();
        assertEquals("{}", sent, "unparseable arguments must not reach the provider");
        assertDoesNotThrow(() -> Util.MAPPER.readTree(sent), "and whatever replaces them has to be valid JSON");
    }

    @Test
    void wellFormedToolArgumentsPassThroughUntouched() {
        String args = "{\"file\":\"x.txt\",\"nested\":{\"deep\":[1,2,3]}}";
        var calls = List.of(new ToolCall("call-1", "read", args));
        var msgs = List.<Message>of(new Message.Assistant("", calls, ""),
                                        new Message.ToolResult("call-1", "read", "contents", false));

        assertEquals(args, ((AiMessage) MessageConverter.toLangChain4j(msgs).get(0)).toolExecutionRequests().get(0)
                                        .arguments());
    }

    /** Absent arguments are as unsendable as broken ones: the wire format wants an object either way. */
    @Test
    void missingArgumentsBecomeAnEmptyObject() {
        assertEquals("{}", MessageConverter.sendableArguments(null));
        assertEquals("{}", MessageConverter.sendableArguments("   "));
    }

    @Test
    void aBlankToolResultIsSentAsSaying() {
        var messages = List.<Message>of(new Message.User("go"),
                                        new Message.Assistant("", List.of(new ToolCall("t1", "bash", "{}")), null),
                                        new Message.ToolResult("t1", "bash", "\r\n", true));

        var converted = MessageConverter.toLangChain4j(messages);

        var result = (ToolExecutionResultMessage) converted.getLast();
        assertEquals("(no output)", result.text(), "several providers reject an empty tool result");
    }
}
