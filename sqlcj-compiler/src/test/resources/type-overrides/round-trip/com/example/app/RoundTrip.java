package com.example.app;

import generated.repositories.NotesRepository;
import generated.rows.NotesRow;
import org.sqlcj.runtime.QueryExecutor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Uses the generated repository as an application that owns its types would. */
public final class RoundTrip {

    private static final UserId FIRST = new UserId(UUID.fromString("00000000-0000-0000-0000-000000000001"));

    private static final UserId SECOND = new UserId(UUID.fromString("00000000-0000-0000-0000-000000000002"));

    private static final Instant EARLY = Instant.parse("2026-01-02T03:04:05Z");

    private static final Instant LATE = Instant.parse("2026-02-02T03:04:05Z");

    private RoundTrip() {
    }

    public static void run(QueryExecutor executor) {
        NotesRepository notes = new NotesRepository(executor);

        NotesRow full = new NotesRow(
            FIRST,
            json("{\"a\": 1, \"b\": [true]}"),
            json("[1, 2]"),
            new Title("first"),
            Feeling.GOOD,
            Feeling.BAD,
            Arrays.asList(Feeling.BAD, null, Feeling.GOOD),
            Duration.ofMinutes(90),
            Duration.ofSeconds(1),
            Arrays.asList(Duration.ofHours(2), null),
            Arrays.asList(SECOND, null),
            EARLY,
            List.of(EARLY, LATE)
        );
        NotesRow sparse = new NotesRow(
            SECOND,
            json("{\"a\": 2}"),
            null,
            new Title("second"),
            Feeling.BAD,
            null,
            List.of(),
            Duration.ZERO,
            null,
            null,
            List.of(),
            LATE,
            null
        );

        assertArrayEquals(
            new int[] {1, 1},
            notes.insertNotes(List.of(params(full), params(sparse)))
        );

        assertEquals(full, notes.getNote(FIRST));
        assertEquals(sparse, notes.getNote(SECOND));
        assertEquals(List.of(full, sparse), notes.listNotes(Arrays.asList(FIRST, null, SECOND)));
        assertEquals(List.of(new Title("second")), notes.listTitlesCreatedAt(List.of(LATE)));

        NotesRepository.UpdateBodyResult updated = notes.updateBody(json("{\"a\": 3}"), null, FIRST);

        assertEquals(json("{\"a\": 3}"), updated.body());
        assertNull(updated.extra());
        assertEquals(json("{}"), notes.getEmpty().empty());

        assertEquals(List.of(FIRST, SECOND), notes.listContaining(filter("{}", null)));
        assertEquals(List.of(SECOND), notes.listContaining(filter("{\"a\": 2}", null)));
        assertEquals(List.of(FIRST), notes.listContaining(filter("{}", Feeling.GOOD)));

        notes.insertLink(1L, SECOND);
        notes.insertLink(2L, null);

        List<NotesRepository.ListLinksResult> links = notes.listLinks();

        assertEquals(sparse, links.get(0).n());
        assertEquals(SECOND, links.get(0).l().noteId());
        assertNull(links.get(1).n());
        assertNull(links.get(1).l().noteId());
    }

    private static NotesRepository.Filter filter(String part, Feeling mood) {
        return NotesRepository.Filter.builder()
            .part(json(part))
            .mood(mood)
            .pattern("%s%")
            .expression("^[a-z]+$")
            .maximum(10)
            .build();
    }

    private static NotesRepository.InsertNotesParams params(NotesRow row) {
        return new NotesRepository.InsertNotesParams(
            row.id(),
            row.body(),
            row.extra(),
            row.title(),
            row.nnMood(),
            row.nullMood(),
            row.moods(),
            row.span(),
            row.nullSpan(),
            row.spans(),
            row.related(),
            row.createdAt(),
            row.editedAt()
        );
    }

    private static JsonNode json(String text) {
        return JsonMapper.shared().readTree(text);
    }
}
