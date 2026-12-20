/// <reference types="vite/client" />

interface ImportMetaEnv {
  readonly VITE_SUPABASE_URL: string
  readonly VITE_SUPABASE_ANON_KEY: string
  readonly VITE_API_URL?: string
  /** Base URL of the photo-to-lines server, e.g. https://sketch.example.com (the app calls /sketch on it) */
  readonly VITE_SKETCH_API_URL?: string
}

interface ImportMeta {
  readonly env: ImportMetaEnv
}
