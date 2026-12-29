const STORAGE_KEY = "meshrescue.admin.apiBaseUrl";

export const DEFAULT_API_BASE_URL = (import.meta.env.VITE_API_BASE_URL ?? "").trim().replace(/\/+$/, "");

export function validateApiBaseUrl(raw: string): { valid: boolean; normalized: string; error?: string } {
  const trimmed = raw.trim().replace(/\/+$/, "");
  if (trimmed === "") {
    return { valid: true, normalized: "" };
  }
  try {
    const parsed = new URL(trimmed);
    if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
      return {
        valid: false,
        normalized: trimmed,
        error: "Backend URL must use http:// or https://.",
      };
    }
    return { valid: true, normalized: trimmed };
  } catch {
    return {
      valid: false,
      normalized: trimmed,
      error: "Enter a valid URL (for example http://localhost:8080) or leave blank for /api proxy mode.",
    };
  }
}

export function getStoredApiBaseUrl(): string {
  try {
    const stored = window.localStorage.getItem(STORAGE_KEY);
    if (stored === null) {
      return DEFAULT_API_BASE_URL;
    }
    const validation = validateApiBaseUrl(stored);
    return validation.valid ? validation.normalized : DEFAULT_API_BASE_URL;
  } catch {
    return DEFAULT_API_BASE_URL;
  }
}

export function setStoredApiBaseUrl(raw: string): { valid: boolean; normalized: string; error?: string } {
  const result = validateApiBaseUrl(raw);
  if (!result.valid) {
    return result;
  }
  try {
    if (result.normalized === "") {
      window.localStorage.removeItem(STORAGE_KEY);
    } else {
      window.localStorage.setItem(STORAGE_KEY, result.normalized);
    }
  } catch {
    // Ignore storage failures in restricted browser environments.
  }
  return result;
}

export function buildApiUrl(baseUrl: string, path: string): string {
  const normalizedBase = baseUrl.trim().replace(/\/+$/, "");
  const normalizedPath = path.startsWith("/") ? path : `/${path}`;
  return normalizedBase ? `${normalizedBase}${normalizedPath}` : normalizedPath;
}

export function describeApiTarget(baseUrl: string): string {
  const trimmed = baseUrl.trim();
  return trimmed === "" ? "Same-origin /api proxy (Vite dev -> http://localhost:8080)" : trimmed;
}
