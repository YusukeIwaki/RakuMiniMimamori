export function displayName(value: unknown): string | null {
  if (typeof value !== "string") return null;
  const name = value.trim();
  if (!name || [...name].length > 40 || /[\p{Cc}|\u2028-\u202E\u2066-\u2069]/u.test(name)) return null;
  return name;
}
