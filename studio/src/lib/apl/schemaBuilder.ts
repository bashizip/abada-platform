/**
 * The agent output schema as a list of properties, for the property editor of
 * the agent dialog. Only the shapes a person builds by hand round-trip: an
 * object of named properties, each a scalar, an enum of strings, a list or an
 * object one level deep. Anything richer (`$ref`, `oneOf`, patterns, nested
 * lists of objects…) stays in the JSON view, untouched.
 */

export type SchemaPropertyType = 'string' | 'number' | 'integer' | 'boolean' | 'enum' | 'object' | 'array';
export type SchemaItemType = 'string' | 'number' | 'integer' | 'boolean' | 'object';

export interface SchemaProperty {
  name: string;
  type: SchemaPropertyType;
  required: boolean;
  description: string;
  /** `enum` only: the allowed string values. */
  values?: string[];
  /** `array` only: the type of each item. */
  items?: SchemaItemType;
  /** `object`, or `array` of `object`: the nested properties (one level). */
  properties?: SchemaProperty[];
}

/** The confidence field the engine reads when the node has a confidence threshold. */
export const CONFIDENCE_PROPERTY = '_confidence';

type Json = Record<string, unknown>;

const SCALARS = new Set(['string', 'number', 'integer', 'boolean']);
const isObject = (value: unknown): value is Json => typeof value === 'object' && value !== null && !Array.isArray(value);
const keysWithin = (value: Json, allowed: string[]) => Object.keys(value).every((key) => allowed.includes(key));

function propertyFrom(name: string, raw: unknown, required: boolean, depth: number): SchemaProperty | null {
  if (!isObject(raw)) return null;
  const description = typeof raw.description === 'string' ? raw.description : '';
  if (raw.description !== undefined && typeof raw.description !== 'string') return null;

  if (Array.isArray(raw.enum)) {
    if (!keysWithin(raw, ['type', 'enum', 'description'])) return null;
    if ((raw.type !== undefined && raw.type !== 'string') || !raw.enum.every((value) => typeof value === 'string')) return null;
    return { name, type: 'enum', required, description, values: raw.enum as string[] };
  }
  if (typeof raw.type === 'string' && SCALARS.has(raw.type)) {
    if (!keysWithin(raw, ['type', 'description'])) return null;
    return { name, type: raw.type as SchemaPropertyType, required, description };
  }
  if (raw.type === 'object' && depth === 0) {
    if (!keysWithin(raw, ['type', 'properties', 'required', 'description'])) return null;
    const nested = propertiesFrom(raw, depth + 1);
    return nested ? { name, type: 'object', required, description, properties: nested } : null;
  }
  if (raw.type === 'array') {
    if (!keysWithin(raw, ['type', 'items', 'description']) || !isObject(raw.items)) return null;
    const items = raw.items;
    if (typeof items.type === 'string' && SCALARS.has(items.type) && keysWithin(items, ['type'])) {
      return { name, type: 'array', required, description, items: items.type as SchemaItemType };
    }
    if (items.type === 'object' && depth === 0 && keysWithin(items, ['type', 'properties', 'required'])) {
      const nested = propertiesFrom(items, depth + 1);
      return nested ? { name, type: 'array', required, description, items: 'object', properties: nested } : null;
    }
    return null;
  }
  return null;
}

function propertiesFrom(schema: Json, depth: number): SchemaProperty[] | null {
  const properties = schema.properties ?? {};
  const required = schema.required ?? [];
  if (!isObject(properties) || !Array.isArray(required) || !required.every((name) => typeof name === 'string')) return null;
  if (!(required as string[]).every((name) => name in properties)) return null;
  const result: SchemaProperty[] = [];
  for (const [name, raw] of Object.entries(properties)) {
    const property = propertyFrom(name, raw, (required as string[]).includes(name), depth);
    if (!property) return null;
    result.push(property);
  }
  return result;
}

/**
 * The properties of a schema, or `null` when the schema holds something the
 * property editor cannot show without losing it. No schema is an empty list.
 */
export function schemaToProperties(schema: Record<string, unknown> | undefined): SchemaProperty[] | null {
  if (schema === undefined || Object.keys(schema).length === 0) return [];
  if (schema.type !== 'object' || !keysWithin(schema, ['type', 'properties', 'required'])) return null;
  return propertiesFrom(schema, 0);
}

function objectSchema(properties: SchemaProperty[]): Json {
  // Unnamed rows are drafts; of two rows with one name, the first is kept.
  const seen = new Set<string>();
  const named = properties.filter((property) => {
    const name = property.name.trim();
    if (!name || seen.has(name)) return false;
    seen.add(name);
    return true;
  });
  const schema: Json = {
    type: 'object',
    properties: Object.fromEntries(named.map((property) => [property.name.trim(), propertySchema(property)])),
  };
  const required = named.filter((property) => property.required).map((property) => property.name.trim());
  if (required.length) schema.required = required;
  return schema;
}

function propertySchema(property: SchemaProperty): Json {
  const description = property.description.trim() ? { description: property.description.trim() } : {};
  switch (property.type) {
    case 'enum':
      return { type: 'string', enum: (property.values ?? []).filter((value) => value.trim()), ...description };
    case 'object':
      return { ...objectSchema(property.properties ?? []), ...description };
    case 'array':
      return {
        type: 'array',
        items: property.items === 'object' ? objectSchema(property.properties ?? []) : { type: property.items ?? 'string' },
        ...description,
      };
    default:
      return { type: property.type, ...description };
  }
}

/** The JSON Schema for a list of properties; no properties is no schema. Unnamed rows are left out. */
export function propertiesToSchema(properties: SchemaProperty[]): Record<string, unknown> | undefined {
  if (!properties.some((property) => property.name.trim())) return undefined;
  return objectSchema(properties);
}

/** A name not yet used among `properties`: `field`, `field_2`, … */
export function freshPropertyName(properties: SchemaProperty[], base = 'field'): string {
  const taken = new Set(properties.map((property) => property.name));
  let name = base;
  for (let n = 2; taken.has(name); n++) name = `${base}_${n}`;
  return name;
}

/**
 * Adds the `_confidence` number (0–100, required) the engine reads when the
 * node has a confidence threshold; a list that already has it is returned as is.
 */
export function withConfidence(properties: SchemaProperty[]): SchemaProperty[] {
  if (properties.some((property) => property.name === CONFIDENCE_PROPERTY)) return properties;
  return [...properties, {
    name: CONFIDENCE_PROPERTY, type: 'number', required: true,
    description: 'How sure the model is, from 0 to 100.',
  }];
}
