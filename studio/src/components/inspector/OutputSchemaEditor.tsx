import React, { useState } from 'react';
import { ArrowDown, ArrowUp, Braces, ListTree, Plus, Trash2 } from 'lucide-react';
import {
  CONFIDENCE_PROPERTY, freshPropertyName, propertiesToSchema, schemaToProperties, withConfidence,
  type SchemaItemType, type SchemaProperty, type SchemaPropertyType,
} from '@/lib/apl/schemaBuilder';
import { TEXTAREA } from './fieldStyles';

const TYPES: { value: SchemaPropertyType; label: string }[] = [
  { value: 'string', label: 'Text' },
  { value: 'number', label: 'Number' },
  { value: 'integer', label: 'Whole number' },
  { value: 'boolean', label: 'Yes / no' },
  { value: 'enum', label: 'One of…' },
  { value: 'object', label: 'Object' },
  { value: 'array', label: 'List' },
];
const ITEM_TYPES: { value: SchemaItemType; label: string }[] = [
  { value: 'string', label: 'of text' },
  { value: 'number', label: 'of numbers' },
  { value: 'integer', label: 'of whole numbers' },
  { value: 'boolean', label: 'of yes / no' },
  { value: 'object', label: 'of objects' },
];

// Sized cells for the property rows (the shared field styles are full width).
const CELL = 'rounded-lg border border-hairline bg-mocha px-2.5 py-1.5 text-xs text-linen placeholder:text-sand-dim focus:border-saffron focus:outline-none';
const SMALL_SELECT = `${CELL} py-1`;

const blank = (properties: SchemaProperty[]): SchemaProperty => ({
  name: freshPropertyName(properties), type: 'string', required: false, description: '',
});

/** One level of properties: rows that add, remove, reorder and nest. */
const PropertyRows: React.FC<{
  properties: SchemaProperty[];
  onChange: (properties: SchemaProperty[]) => void;
  nested?: boolean;
  label: string;
}> = ({ properties, onChange, nested = false, label }) => {
  const replace = (index: number, patch: Partial<SchemaProperty>) =>
    onChange(properties.map((property, at) => (at === index ? { ...property, ...patch } : property)));
  const move = (index: number, by: number) => {
    const next = [...properties];
    const [moved] = next.splice(index, 1);
    next.splice(index + by, 0, moved);
    onChange(next);
  };
  const names = properties.map((property) => property.name.trim());

  return (
    <div className={nested ? 'space-y-2 border-l-2 border-hairline pl-3' : 'space-y-2'} role="group" aria-label={label}>
      {properties.map((property, index) => {
        const duplicate = property.name.trim() !== '' && names.indexOf(property.name.trim()) !== index;
        const hasChildren = property.type === 'object' || (property.type === 'array' && property.items === 'object');
        return (
          <div key={index} className="space-y-2 rounded-lg border border-hairline bg-charcoal p-2.5">
            <div className="flex flex-wrap items-center gap-2">
              <input aria-label={`Property name ${index + 1}`} value={property.name} placeholder="name"
                className={`${CELL} w-44 font-mono ${duplicate ? 'border-desert-rose' : ''}`}
                onChange={(event) => replace(index, { name: event.target.value })} />
              <select aria-label={`Property type ${property.name || index + 1}`} value={property.type} className={SMALL_SELECT}
                onChange={(event) => {
                  const type = event.target.value as SchemaPropertyType;
                  replace(index, {
                    type,
                    values: type === 'enum' ? (property.values ?? ['']) : undefined,
                    items: type === 'array' ? (property.items ?? 'string') : undefined,
                    properties: type === 'object' ? (property.properties ?? []) : undefined,
                  });
                }}>
                {TYPES.filter((type) => !nested || type.value !== 'object').map((type) => (
                  <option key={type.value} value={type.value}>{type.label}</option>
                ))}
              </select>
              {property.type === 'array' && (
                <select aria-label={`Item type ${property.name || index + 1}`} value={property.items ?? 'string'} className={SMALL_SELECT}
                  onChange={(event) => {
                    const items = event.target.value as SchemaItemType;
                    replace(index, { items, properties: items === 'object' ? (property.properties ?? []) : undefined });
                  }}>
                  {ITEM_TYPES.filter((type) => !nested || type.value !== 'object').map((type) => (
                    <option key={type.value} value={type.value}>{type.label}</option>
                  ))}
                </select>
              )}
              <label className="flex items-center gap-1.5 text-[11px] text-linen-muted">
                <input type="checkbox" checked={property.required} aria-label={`Required ${property.name || index + 1}`}
                  onChange={(event) => replace(index, { required: event.target.checked })} className="accent-saffron" />
                Required
              </label>
              <span className="ml-auto flex items-center gap-0.5">
                <button type="button" aria-label={`Move ${property.name || 'property'} up`} disabled={index === 0}
                  onClick={() => move(index, -1)} className="rounded p-1 text-sand hover:text-linen disabled:opacity-30">
                  <ArrowUp className="h-3 w-3" />
                </button>
                <button type="button" aria-label={`Move ${property.name || 'property'} down`} disabled={index === properties.length - 1}
                  onClick={() => move(index, 1)} className="rounded p-1 text-sand hover:text-linen disabled:opacity-30">
                  <ArrowDown className="h-3 w-3" />
                </button>
                <button type="button" aria-label={`Remove ${property.name || 'property'}`}
                  onClick={() => onChange(properties.filter((_, at) => at !== index))}
                  className="rounded p-1 text-sand hover:text-desert-rose">
                  <Trash2 className="h-3 w-3" />
                </button>
              </span>
            </div>
            {duplicate && <p role="alert" className="text-[10px] text-desert-rose">Another property already has this name; only the first is kept.</p>}
            <input aria-label={`Description ${property.name || index + 1}`} value={property.description}
              placeholder="What the model should put here (sent to the model as part of the schema)"
              className={`${CELL} w-full`} onChange={(event) => replace(index, { description: event.target.value })} />
            {property.type === 'enum' && (
              <input aria-label={`Allowed values ${property.name || index + 1}`} value={(property.values ?? []).join(', ')}
                placeholder="Allowed values, separated by commas: approve, review, reject" className={`${CELL} w-full font-mono`}
                onChange={(event) => replace(index, { values: event.target.value.split(',').map((value) => value.trim()) })} />
            )}
            {hasChildren && (
              <PropertyRows nested label={`Properties of ${property.name || 'object'}`}
                properties={property.properties ?? []} onChange={(children) => replace(index, { properties: children })} />
            )}
          </div>
        );
      })}
      <button type="button" onClick={() => onChange([...properties, blank(properties)])}
        className="flex items-center gap-1 text-xs font-medium text-amethyst hover:text-amethyst-bright">
        <Plus className="h-3 w-3" /> Add {nested ? 'a nested property' : 'a property'}
      </button>
    </div>
  );
};

/**
 * The agent's output schema, built from properties or written as JSON. Both
 * views edit the same `output_schema`; a schema the property view cannot show
 * whole (refs, combinators, patterns…) stays in the JSON view.
 */
export const OutputSchemaEditor: React.FC<{
  schema: Record<string, unknown> | undefined;
  onChange: (schema: Record<string, unknown> | undefined) => void;
  /** The node has a confidence threshold: offer to add `_confidence`. */
  needsConfidence: boolean;
}> = ({ schema, onChange, needsConfidence }) => {
  const initial = schemaToProperties(schema);
  const [mode, setMode] = useState<'properties' | 'json'>(initial ? 'properties' : 'json');
  const [rows, setRows] = useState<SchemaProperty[]>(initial ?? []);
  const [text, setText] = useState(() => JSON.stringify(schema ?? {}, null, 2));
  const [jsonError, setJsonError] = useState<string | null>(null);

  const fromRows = (next: SchemaProperty[]) => {
    setRows(next);
    const nextSchema = propertiesToSchema(next);
    setText(JSON.stringify(nextSchema ?? {}, null, 2));
    onChange(nextSchema);
  };

  const fromText = (value: string) => {
    setText(value);
    try {
      const parsed: unknown = value.trim() ? JSON.parse(value) : {};
      if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) {
        setJsonError('The schema must be a JSON object.');
        return;
      }
      setJsonError(null);
      const nextSchema = Object.keys(parsed).length ? parsed as Record<string, unknown> : undefined;
      onChange(nextSchema);
      const parsedRows = schemaToProperties(nextSchema);
      if (parsedRows) setRows(parsedRows);
    } catch (error) {
      setJsonError(error instanceof Error ? error.message : 'Invalid JSON');
    }
  };

  const representable = schemaToProperties(schema) !== null;
  const missingConfidence = needsConfidence && !rows.some((row) => row.name === CONFIDENCE_PROPERTY);

  return (
    <div className="space-y-3">
      <div className="flex items-center gap-2">
        <div role="tablist" aria-label="Schema view" className="inline-flex rounded-lg border border-hairline bg-charcoal p-0.5">
          <button type="button" role="tab" aria-selected={mode === 'properties'} disabled={!representable && mode === 'json'}
            title={representable ? undefined : 'This schema uses JSON Schema features the property view cannot show'}
            onClick={() => {
              const parsed = schemaToProperties(schema);
              if (parsed) setRows(parsed);
              setMode('properties');
            }}
            className={`flex items-center gap-1 rounded-md px-2.5 py-1 text-[11px] disabled:opacity-40 ${mode === 'properties' ? 'bg-mocha-hover text-linen' : 'text-sand hover:text-linen'}`}>
            <ListTree className="h-3 w-3" /> Properties
          </button>
          <button type="button" role="tab" aria-selected={mode === 'json'}
            onClick={() => {
              setText(JSON.stringify(schema ?? {}, null, 2));
              setJsonError(null);
              setMode('json');
            }}
            className={`flex items-center gap-1 rounded-md px-2.5 py-1 text-[11px] ${mode === 'json' ? 'bg-mocha-hover text-linen' : 'text-sand hover:text-linen'}`}>
            <Braces className="h-3 w-3" /> JSON
          </button>
        </div>
        {missingConfidence && mode === 'properties' && (
          <button type="button" onClick={() => fromRows(withConfidence(rows))}
            className="ml-auto flex items-center gap-1 rounded-md border border-amethyst/40 px-2 py-1 text-[11px] text-amethyst hover:bg-amethyst/10">
            <Plus className="h-3 w-3" /> Add <code className="font-mono">_confidence</code>
          </button>
        )}
      </div>

      {missingConfidence && (
        <p className="text-[10px] leading-relaxed text-saffron">
          This agent has a confidence threshold, so its result needs a <code className="font-mono">_confidence</code> number (0–100).
        </p>
      )}

      {mode === 'properties' ? (
        rows.length === 0 ? (
          <div className="space-y-2 rounded-lg border border-dashed border-hairline p-4 text-center">
            <p className="text-[11px] text-sand">No schema: any JSON object is accepted. Describe the result field by field.</p>
            <button type="button" onClick={() => fromRows([blank([])])}
              className="inline-flex items-center gap-1 text-xs font-medium text-amethyst hover:text-amethyst-bright">
              <Plus className="h-3 w-3" /> Add the first property
            </button>
          </div>
        ) : (
          <PropertyRows properties={rows} onChange={fromRows} label="Output properties" />
        )
      ) : (
        <div className="space-y-1">
          <textarea aria-label="Output schema JSON" rows={14} value={text} spellCheck={false}
            className={`${TEXTAREA} font-mono text-[11px]`} placeholder='{"type": "object"}'
            onChange={(event) => fromText(event.target.value)} />
          {jsonError
            ? <p role="alert" className="text-[10px] text-desert-rose">{jsonError} The last valid schema is kept.</p>
            : !representable && (
              <p className="text-[10px] text-sand">This schema uses features the property view cannot show, so it stays in JSON.</p>
            )}
        </div>
      )}
    </div>
  );
};
