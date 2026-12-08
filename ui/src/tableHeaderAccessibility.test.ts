import { describe, expect, it } from "vitest";

/**
 * PatternFly warns at runtime ("Table headers must have an accessible name") when a <Th> has no text
 * content. Visually empty headers (e.g. action columns) must pass screenReaderText or aria-label.
 */

const SOURCES = import.meta.glob<string>(["./**/*.tsx", "!./**/*.test.tsx"], {
    query: "?raw",
    import: "default",
    eager: true,
});

/** Matches self-closing <Th ... /> elements and <Th ...></Th> elements with only whitespace inside. */
const EMPTY_TH = /<Th\b([^>]*?)\/>|<Th\b([^>]*)>\s*<\/Th>/gs;

describe("table header accessibility", () => {
    it("gives every visually empty <Th> an accessible name", () => {
        const offenders = Object.entries(SOURCES).flatMap(([file, source]) =>
            [...source.matchAll(EMPTY_TH)]
                .filter((match) => !/screenReaderText|aria-label/.test(match[1] ?? match[2] ?? ""))
                .map((match) => `${file}:${source.slice(0, match.index).split("\n").length}`),
        );
        expect(Object.keys(SOURCES).length).toBeGreaterThan(50);
        expect(offenders).toEqual([]);
    });
});
