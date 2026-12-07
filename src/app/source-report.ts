export type FieldValue = string | number | boolean | null;
export type FieldValues = Record<string, FieldValue>;

export interface CatalogField {
  key: string;
  label: string;
  type: string;
  required?: boolean;
  nullable?: boolean;
  nullLabel?: string;
  hasSqlDefault?: boolean;
  options?: { value: string; label: string }[];
  default?: FieldValue;
  help?: string;
}

export function fieldDefaults(fields: CatalogField[]): FieldValues {
  return Object.fromEntries(fields.filter(field => field.default !== undefined)
    .map(field => [field.key, field.default!]));
}

export interface FieldRule { key: string; type: string; from: string; to: string; }

export function validateFieldErrors(fields: CatalogField[], values: FieldValues, rules: FieldRule[] = []): Record<string, string> {
  const errors: Record<string, string> = {};
  for (const field of fields) {
    const value = values[field.key];
    if (field.required && (value == null || value === '')) errors[field.key] = `Заполните поле «${field.label}».`;
    if (value == null || value === '') continue;
    if (field.type === 'date' && !/^\d{4}-\d{2}-\d{2}$/.test(String(value))) errors[field.key] = `Проверьте дату в поле «${field.label}».`;
    if (['decimal', 'numeric', 'money'].includes(field.type) && !/^-?\d+(\.\d+)?$/.test(String(value))) errors[field.key] = `Введите число в поле «${field.label}».`;
    if (['integer', 'bigint'].includes(field.type) && !/^-?\d+$/.test(String(value))) errors[field.key] = `Введите целое число в поле «${field.label}».`;
  }
  for (const rule of rules) {
    const start = values[rule.from], end = values[rule.to];
    if (rule.type === 'dateOrder' && typeof start === 'string' && typeof end === 'string' && start > end) {
      errors[rule.to] = 'Дата окончания должна быть не раньше даты начала.';
    }
  }
  return errors;
}
