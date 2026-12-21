import en from "./en.json";
import id from "./id.json";

export type TranslationKey = keyof typeof en;
const dicts: Record<"en" | "id", Record<string, string>> = { en, id };

export function resolveLang(setting: string): "en" | "id" {
  if (setting === "en" || setting === "id") return setting;
  return navigator.language.toLowerCase().startsWith("id") ? "id" : "en";
}

export function t(setting: string, key: TranslationKey, vars?: Record<string, string | number>): string {
  const lang = resolveLang(setting);
  let text = dicts[lang][key] ?? dicts.en[key] ?? key;
  if (vars) {
    for (const [k, v] of Object.entries(vars)) {
      text = text.replaceAll(`{${k}}`, String(v));
    }
  }
  return text;
}
