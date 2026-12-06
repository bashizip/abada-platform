import React, { useMemo } from 'react';
import { VALUE_TONE } from './jsonLayout';
import { tokenizeJsonSource, type SourceTokenKind } from './jsonSourceTokens';

const TOKEN_TONE: Record<SourceTokenKind, string> = {
  key: 'text-mineral-teal',
  string: VALUE_TONE.string,
  number: VALUE_TONE.number,
  boolean: VALUE_TONE.boolean,
  null: VALUE_TONE.null,
  punct: 'text-sand-dim',
  plain: 'text-linen',
};

const LAYER = 'col-start-1 row-start-1 m-0 whitespace-pre px-2.5 py-1.5 font-mono text-[11px] leading-relaxed';

/**
 * An editable JSON text area with syntax highlighting: a transparent textarea
 * over the highlighted text. Both share one grid cell, so the text sets the
 * height and the frame scrolls them together.
 */
export const JsonCodeEditor: React.FC<{
  value: string;
  onChange: (value: string) => void;
  label: string;
  placeholder?: string;
  invalid?: boolean;
}> = ({ value, onChange, label, placeholder, invalid = false }) => {
  const tokens = useMemo(() => tokenizeJsonSource(value), [value]);
  return (
    <div className={`max-h-[28rem] min-h-[8rem] overflow-auto rounded-lg border bg-charcoal focus-within:border-saffron ${invalid ? 'border-desert-rose' : 'border-hairline'}`}>
      <div className="grid min-w-max">
        <div aria-hidden="true" className={`${LAYER} pointer-events-none`}>
          {value
            ? tokens.map((token, index) => <span key={index} className={TOKEN_TONE[token.kind]}>{token.text}</span>)
            : <span className="text-sand-dim">{placeholder}</span>}
          {/* Keeps a last empty line as tall as the textarea's. */}
          {'\n '}
        </div>
        <textarea aria-label={label} value={value} spellCheck={false} wrap="off"
          onChange={(event) => onChange(event.target.value)}
          onKeyDown={(event) => {
            if (event.key !== 'Tab' || event.shiftKey) return;
            event.preventDefault();
            // insertText keeps the textarea's own undo history.
            if (!document.execCommand?.('insertText', false, '  ')) {
              const target = event.currentTarget;
              const start = target.selectionStart;
              onChange(`${value.slice(0, start)}  ${value.slice(target.selectionEnd)}`);
              requestAnimationFrame(() => { target.selectionStart = target.selectionEnd = start + 2; });
            }
          }}
          className={`${LAYER} h-full w-full resize-none overflow-hidden bg-transparent text-transparent caret-saffron outline-none selection:bg-amethyst/40`}
          style={{ WebkitTextFillColor: 'transparent' }} />
      </div>
    </div>
  );
};
