import { describe, expect, it } from 'vitest';
import { tokenizeJsonSource } from './jsonSourceTokens';

describe('tokenizeJsonSource', () => {
  it('colours keys, values and punctuation', () => {
    const kinds = tokenizeJsonSource('{"a": "x", "n": -1.5e2, "b": true, "z": null}')
      .filter((token) => token.text.trim()).map((token) => `${token.kind}:${token.text}`);
    expect(kinds).toEqual([
      'punct:{', 'key:"a"', 'punct::', 'string:"x"', 'punct:,', 'key:"n"', 'punct::', 'number:-1.5e2', 'punct:,',
      'key:"b"', 'punct::', 'boolean:true', 'punct:,', 'key:"z"', 'punct::', 'null:null', 'punct:}',
    ]);
  });

  it('keeps every character of text that is not valid JSON', () => {
    const source = '{"open: \\"x\n  bad tokens ]] "';
    expect(tokenizeJsonSource(source).map((token) => token.text).join('')).toBe(source);
  });
});
