package org.pijota.agent;

import org.pijota.messages.Message;
import org.pijota.modes.SyntaxHighlighter;
import org.pijota.util.Platform;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

public final class FileReferenceResolver {
    private final Path cwd;

    public FileReferenceResolver(Path cwd) {
        this.cwd = cwd;
    }

    /** The result of expanding {@code @}-references: inlined text plus any image files pulled out as attachments. */
    public record Expansion(String text, List<Message.Attachment> attachments) {
    }

    public Expansion expand(String text) {
        var attachments = new ArrayList<Message.Attachment>();
        var result = new StringBuilder();
        int i = 0;
        while (i < text.length()) {
            if (text.charAt(i) == '@' && (i == 0 || Character.isWhitespace(text.charAt(i - 1)))) {
                int start = i;
                i++;
                // @"…" / @'…' allow paths with spaces (e.g. from fzf completion). Double quotes honor \" and \\
                // escapes;
                // single quotes are literal. An unquoted reference runs to the next whitespace, as before.
                char quote = i < text.length() && (text.charAt(i) == '"' || text.charAt(i) == '\'')
                                                ? text.charAt(i)
                                                : 0;
                StringBuilder ref = new StringBuilder();
                if (quote != 0) {
                    i++; // past the opening quote
                    while (i < text.length() && text.charAt(i) != quote) {
                        if (quote == '"' && text.charAt(i) == '\\' && i + 1 < text.length())
                            i++; // \" or \\ → take the next char literally
                        ref.append(text.charAt(i));
                        i++;
                    }
                    if (i < text.length())
                        i++; // past the closing quote
                } else {
                    while (i < text.length() && !Character.isWhitespace(text.charAt(i))) {
                        ref.append(text.charAt(i));
                        i++;
                    }
                }
                String path = ref.toString();
                if (quote != 0 || Platform.hasPathSeparator(path) || path.contains("*")) {
                    if (mediaMime(path) != null && !path.contains("*")) {
                        // a recognized media / office-doc file → attach it; if too large or unreadable, say so rather
                        // than falling through to a (failed) text inline that would leave the raw @path in the prompt
                        Message.Attachment media = mediaAttachment(path);
                        if (media != null) {
                            attachments.add(media);
                            result.append("[").append(media.filename()).append("]");
                        } else {
                            result.append("[").append(path).append(", too large or unreadable]");
                        }
                    } else if (AttachmentMessages.unsupportedImagePathLabel(path) != null && !path.contains("*")) {
                        // a recognized image format the providers can't read (HEIC/TIFF/BMP). Say so, don't inline
                        // bytes
                        result.append("[").append(AttachmentMessages.unsupportedImagePath(path)).append(']');
                    } else {
                        String expanded = resolve(path);
                        result.append(expanded.isEmpty() ? text.substring(start, i) : expanded);
                    }
                } else {
                    result.append(text, start, i);
                }
            } else {
                result.append(text.charAt(i));
                i++;
            }
        }
        return new Expansion(result.toString(), attachments);
    }

    /**
     * Formats a path as an {@code @}-reference for the input buffer (e.g. fzf completion), round-tripping through
     * {@link #expand}'s quote-aware parser. A slash-less name gets a {@code ./} so it parses as a path rather than a
     * bare {@code @word} (which the resolver leaves literal). The result is double-quoted, with {@code \\} and
     * {@code "} escaped (apostrophes need none inside double quotes), when it contains whitespace or starts with a
     * quote; otherwise it's emitted bare. An inner {@code @} is harmless (only a boundary {@code @} triggers parsing).
     */
    public static String reference(String path) {
        String p = Platform.hasPathSeparator(path) || path.contains("*") ? path : "./" + path;
        boolean quote = p.isEmpty() || p.charAt(0) == '"' || p.charAt(0) == '\''
                                        || p.chars().anyMatch(Character::isWhitespace);
        return quote ? "@\"" + p.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" : "@" + p;
    }

    /**
     * Why {@code ref} cannot be attached, or null when it can: a missing file, something that is not a file, media too
     * large to send, or bytes that are neither media nor text. Asked of the command line's {@code @file} before
     * anything is sent, so a typo costs no turn and an unreadable file is never left in the prompt as a bare
     * {@code @path}.
     */
    public String unattachable(String ref) {
        Path file = resolveBase().resolve(stripHome(ref)).normalize();
        if (!Files.exists(file))
            return "no such file: " + ref;
        if (!Files.isRegularFile(file))
            return "not a file: " + ref;
        try {
            if (mediaMime(ref) != null)
                return Files.size(file) > Message.Attachment.MAX_BYTES
                                                ? ref + " is too large to attach (over " + Message.Attachment.MAX_BYTES
                                                                                / (1024 * 1024) + " MB)"
                                                : null;
            Files.readString(file); // anything else is inlined, so it has to read as text
            return null;
        } catch (CharacterCodingException e) {
            return ref + " is not text, an image, a PDF, audio or video";
        } catch (IOException e) {
            return "cannot read " + ref + ": " + e.getMessage();
        }
    }

    /**
     * Resolves {@code ref} to a base64 attachment for media / office documents (image, pdf, audio, video, docx, …), or
     * {@code null} if it isn't a recognized (small enough) media/doc file. Those stay on the inline-text path.
     */
    private Message.Attachment mediaAttachment(String ref) {
        if (ref.contains("*") || ref.contains("?"))
            return null; // globs stay on the text path
        String mime = mediaMime(ref);
        if (mime == null)
            return null;
        try {
            Path file = resolveBase().resolve(stripHome(ref)).normalize();
            if (!Files.isRegularFile(file) || Files.size(file) > Message.Attachment.MAX_BYTES)
                return null;
            String base64 = Base64.getEncoder().encodeToString(Files.readAllBytes(file));
            return new Message.Attachment(mime, base64, file.getFileName().toString());
        } catch (Exception ignored) {
            return null;
        }
    }

    // Media & office-doc extensions sent as attachments (image/pdf/audio/video gate on the model; docx/xlsx/pptx are
    // extracted to text downstream). Plain text / code returns null here and is inlined instead.
    private static String mediaMime(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return switch (n.substring(n.lastIndexOf('.') + 1)) {
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            case "pdf" -> "application/pdf";
            case "mp3" -> "audio/mpeg";
            case "wav" -> "audio/wav";
            case "ogg", "oga" -> "audio/ogg";
            case "m4a", "aac" -> "audio/mp4";
            case "flac" -> "audio/flac";
            case "mp4", "m4v" -> "video/mp4";
            case "webm" -> "video/webm";
            case "mov" -> "video/quicktime";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            default -> null;
        };
    }

    private Path resolveBase() {
        String raw = cwd.toString().replaceAll("\\(.*\\)", "").strip();
        if (raw.startsWith("~"))
            raw = System.getProperty("user.home") + raw.substring(1);
        return Path.of(raw);
    }

    private static String stripHome(String ref) {
        if (ref.startsWith("~")) {
            String home = System.getProperty("user.home");
            return home != null ? home + ref.substring(1) : ref;
        }
        return ref;
    }

    private String resolve(String ref) {
        try {
            Path base = resolveBase();
            ref = stripHome(ref);
            if (ref.contains("*") || ref.contains("?")) {
                var matches = new ArrayList<Path>();
                Path globBase = base;
                String pattern = ref;
                int slash = Math.max(ref.lastIndexOf('/'), ref.lastIndexOf('\\'));
                if (slash >= 0) {
                    globBase = base.resolve(ref.substring(0, slash));
                    pattern = ref.substring(slash + 1);
                }
                try (var stream = Files.newDirectoryStream(globBase, pattern)) {
                    for (Path p : stream)
                        matches.add(p);
                } catch (Exception ignored) {}
                if (matches.isEmpty())
                    return "";
                matches.sort(null);
                var sb = new StringBuilder();
                for (Path p : matches) {
                    sb.append('\n');
                    sb.append(p).append(":\n```").append(
                                                    SyntaxHighlighter.languageForFilename(p.getFileName().toString()))
                                                    .append('\n');
                    sb.append(Files.readString(p)).append('\n');
                    sb.append("```\n");
                }
                return sb.toString();
            }
            Path file = base.resolve(ref).normalize();
            if (!Files.isRegularFile(file))
                return "";
            String content = Files.readString(file);
            if (content.length() > 32_000)
                content = content.substring(0, 32_000) + "\n... (truncated)";
            return "\n" + file + ":\n```" + SyntaxHighlighter.languageForFilename(file.getFileName().toString()) + "\n"
                                            + content + "\n```\n";
        } catch (Exception ignored) {}
        return "";
    }
}
