/** Tokens of JSON source text being edited, for the highlighted JSON editor. */

export type SourceTokenKind = 'key' | 'string' | 'number' | 'boolean' | 'null' | 'punct' | 'plain';

// A string (closed or still being typed), a number, a literal, punctuation, or anything else.
const TOKEN = /("(?:\\.|[^"\\\n])*"?)|(-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)|\b(true|false)\b|\b(null)\b|([{}[\]:,])|(\s+|[^\s"{}[\]:,]+)/g;

/**
 * Splits JSON source text into coloured tokens. It reads text being edited, so
 * it never fails: whatever is not JSON is kept as plain text.
 */
export function tokenizeJsonSource(source: string): { text: string; kind: SourceTokenKind }[] {
  const tokens: { text: string; kind: SourceTokenKind }[] = [];
  for (const match of source.matchAll(TOKEN)) {
    const [text, string, number, boolean, literalNull, punct] = match;
    let kind: SourceTokenKind = 'plain';
    if (string !== undefined) {
      const after = source.slice((match.index ?? 0) + text.length);
      kind = /^\s*:/.test(after) ? 'key' : 'string';
    } else if (number !== undefined) kind = 'number';
    else if (boolean !== undefined) kind = 'boolean';
    else if (literalNull !== undefined) kind = 'null';
    else if (punct !== undefined) kind = 'punct';
    tokens.push({ text, kind });
  }
  return tokens;
}
