/// <reference types="vite/client" />

interface ImportMetaEnv {
  readonly VITE_SUPABASE_URL: string
  readonly VITE_SUPABASE_ANON_KEY: string
  readonly VITE_API_URL?: string
  /** Full URL of the photo-to-lines endpoint, e.g. https://sketch.example.com/sketch */
  readonly VITE_SKETCH_API_URL?: string
}

interface ImportMeta {
  readonly env: ImportMetaEnv
}
