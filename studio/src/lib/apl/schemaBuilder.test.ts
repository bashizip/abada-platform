import { describe, expect, it } from 'vitest';
import {
  CONFIDENCE_PROPERTY, freshPropertyName, propertiesToSchema, schemaToProperties, withConfidence, type SchemaProperty,
} from './schemaBuilder';

const claim: Record<string, unknown> = {
  type: 'object',
  properties: {
    decision: { type: 'string', enum: ['approve', 'review', 'reject'], description: 'What to do with the claim' },
    amount: { type: 'number' },
    reasons: { type: 'array', items: { type: 'string' } },
    flagged: { type: 'boolean' },
    contact: {
      type: 'object',
      properties: { email: { type: 'string' }, phone: { type: 'string' } },
      required: ['email'],
    },
    lines: {
      type: 'array',
      items: { type: 'object', properties: { label: { type: 'string' }, total: { type: 'integer' } }, required: ['label'] },
    },
  },
  required: ['decision', 'amount'],
};

describe('schemaBuilder', () => {
  it('round-trips the shapes the property editor shows', () => {
    const properties = schemaToProperties(claim);
    expect(properties).not.toBeNull();
    expect(properties!.map((property) => [property.name, property.type, property.required])).toEqual([
      ['decision', 'enum', true], ['amount', 'number', true], ['reasons', 'array', false],
      ['flagged', 'boolean', false], ['contact', 'object', false], ['lines', 'array', false],
    ]);
    expect(propertiesToSchema(properties!)).toEqual(claim);
  });

  it('treats no schema as no properties, and no named property as no schema', () => {
    expect(schemaToProperties(undefined)).toEqual([]);
    expect(schemaToProperties({})).toEqual([]);
    expect(propertiesToSchema([])).toBeUndefined();
    expect(propertiesToSchema([{ name: ' ', type: 'string', required: true, description: '' }])).toBeUndefined();
  });

  it('refuses schemas it would lose something from', () => {
    expect(schemaToProperties({ type: 'object', properties: { a: { $ref: '#/defs/a' } } })).toBeNull();
    expect(schemaToProperties({ oneOf: [{ type: 'string' }] })).toBeNull();
    expect(schemaToProperties({ type: 'object', properties: { a: { type: 'string', pattern: '^x' } } })).toBeNull();
    expect(schemaToProperties({ type: 'object', additionalProperties: false, properties: {} })).toBeNull();
    expect(schemaToProperties({
      type: 'object',
      properties: { a: { type: 'object', properties: { b: { type: 'object', properties: {} } } } },
    })).toBeNull();
    expect(schemaToProperties({ type: 'object', properties: {}, required: ['missing'] })).toBeNull();
  });

  it('writes enums, nested objects and lists of objects', () => {
    const properties: SchemaProperty[] = [
      { name: 'status', type: 'enum', required: true, description: '', values: ['ok', '', 'ko'] },
      { name: 'items', type: 'array', required: false, description: 'Lines', items: 'object',
        properties: [{ name: 'sku', type: 'string', required: true, description: '' }] },
    ];
    expect(propertiesToSchema(properties)).toEqual({
      type: 'object',
      properties: {
        status: { type: 'string', enum: ['ok', 'ko'] },
        items: {
          type: 'array', description: 'Lines',
          items: { type: 'object', properties: { sku: { type: 'string' } }, required: ['sku'] },
        },
      },
      required: ['status'],
    });
  });

  it('adds the confidence score once', () => {
    const once = withConfidence([]);
    expect(once).toHaveLength(1);
    expect(once[0]).toMatchObject({ name: CONFIDENCE_PROPERTY, type: 'number', required: true });
    expect(withConfidence(once)).toBe(once);
  });

  it('names new properties without clashing', () => {
    const taken: SchemaProperty[] = [
      { name: 'field', type: 'string', required: false, description: '' },
      { name: 'field_2', type: 'string', required: false, description: '' },
    ];
    expect(freshPropertyName(taken)).toBe('field_3');
    expect(freshPropertyName([])).toBe('field');
  });
});
