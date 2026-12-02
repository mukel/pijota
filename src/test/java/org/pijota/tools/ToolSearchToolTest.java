package org.pijota.tools;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ToolSearchToolTest {

    @Test
    void tokenizeSplitsIdentifiersRemovesStopWordsAndStemsPlurals() {
        assertEquals(List.of("search", "git", "hub", "issue", "user"),
                                        ToolSearchTool.tokenize("searchGitHubIssues for the user"));
        assertEquals(List.of("query", "database"), ToolSearchTool.tokenize("query_databases"));
    }

    @Test
    void toolSearchIsHiddenWhenNoDeferredToolsExistAndVisibleWhenPresent() {
        var registry = new ToolRegistry();
        registry.registerBuiltin(new ToolSearchTool(registry));
        registry.registerBuiltin(new ReadTool());

        assertFalse(registry.activeToolNames().contains(ToolSearchTool.NAME),
                                        "tool_search must stay hidden when no deferred tools exist");

        registry.register(Tool.named("mcp__gh__create_issue").description("Create a GitHub issue").deferred(true)
                                        .stringParam("title", "Issue title", true)
                                        .run((a, c) -> Tool.ToolResult.success("ok")).toTool());

        assertTrue(registry.activeToolNames().contains(ToolSearchTool.NAME),
                                        "tool_search activates when deferred tools exist");
        assertFalse(registry.activeToolNames().contains("mcp__gh__create_issue"),
                                        "deferred tool stays out of activeTools until loaded");
    }

    @Test
    void executeRanksMatchesActivatesThemAndHidesToolSearchOnceAllLoaded() throws Exception {
        var registry = new ToolRegistry();
        var search = new ToolSearchTool(registry);
        registry.registerBuiltin(search);
        registry.register(Tool.named("mcp__slack__post_message").description("Send a message to a Slack channel")
                                        .deferred(true).stringParam("channel", "Channel id", true)
                                        .run((a, c) -> Tool.ToolResult.success("ok")).toTool());
        registry.register(Tool.named("mcp__gh__list_issues").description("Search and list GitHub repository issues")
                                        .deferred(true).stringParam("repo", "owner/repo", true)
                                        .run((a, c) -> Tool.ToolResult.success("ok")).toTool());

        var res = search.execute("tc1", new Tool.Args(Map.of("query", "github issues", "limit", 1)), null).get(1,
                                        TimeUnit.SECONDS);
        assertFalse(res.isError());
        assertTrue(res.content().contains("mcp__gh__list_issues"), res.content());
        assertFalse(res.content().contains("mcp__slack__post_message"), res.content());
        assertTrue(registry.activeToolNames().contains("mcp__gh__list_issues"));
        assertFalse(registry.activeToolNames().contains("mcp__slack__post_message"));
        assertTrue(registry.activeToolNames().contains(ToolSearchTool.NAME), "slack tool is still deferred");

        // Wildcard loads remaining deferred tool; tool_search hides again once nothing deferred remains.
        var rest = search.execute("tc2", new Tool.Args(Map.of("query", "*")), null).get(1, TimeUnit.SECONDS);
        assertTrue(rest.content().contains("mcp__slack__post_message"), rest.content());
        assertTrue(registry.activeToolNames().contains("mcp__slack__post_message"));
        assertFalse(registry.activeToolNames().contains(ToolSearchTool.NAME),
                                        "tool_search hides once all deferred tools are loaded");
    }
}
