import React, { useCallback, useEffect, useState } from 'react';
import { RefreshCw, Search } from 'lucide-react';

/** A vendor catalogue entry (preview url / name / id), as served by /api/catalogue/* */
interface CatTemplate { id: string; name?: string; preview_url?: string }
interface CatFont { id: string; name?: string; cover?: string; file?: string }
interface CatStickerPack { name?: string; items: string[] }
interface CatManual { id: string; title?: string; type?: string; lang?: string; file?: string }

interface CataloguePanelProps {
  onInsertImage: (src: string, name: string) => void;
  onToast: (msg: string) => void;
}

type CatTab = 'templates' | 'fonts' | 'stickers' | 'manuals';

/**
 * Vendor catalogue picker (ported from the legacy fichero-web studio).
 * Reads the scraper's SQLite cache through /api/catalogue/*. A picked preview
 * is inserted as an image element (the vendor API only gives preview art).
 */
export const CataloguePanel: React.FC<CataloguePanelProps> = ({ onInsertImage, onToast }) => {
  const [tab, setTab] = useState<CatTab>('templates');
  const [q, setQ] = useState('');
  const [loading, setLoading] = useState(false);
  const [available, setAvailable] = useState(true);
  const [templates, setTemplates] = useState<CatTemplate[]>([]);
  const [fonts, setFonts] = useState<CatFont[]>([]);
  const [packs, setPacks] = useState<CatStickerPack[]>([]);
  const [manuals, setManuals] = useState<CatManual[]>([]);

  const load = useCallback(async (which: CatTab, query: string) => {
    setLoading(true);
    try {
      if (which === 'templates') {
        const r = await fetch(`/api/catalogue/templates?q=${encodeURIComponent(query)}&per=60`).then((x) => x.json());
        setTemplates(r.rows || []);
      } else if (which === 'fonts') {
        const r = await fetch('/api/catalogue/fonts').then((x) => x.json());
        setFonts(r.fonts || []);
      } else if (which === 'stickers') {
        const r = await fetch('/api/catalogue/stickers').then((x) => x.json());
        setPacks(r.packs || []);
      } else {
        const r = await fetch('/api/catalogue/manuals').then((x) => x.json());
        setManuals(r.manuals || []);
      }
    } catch {
      setAvailable(false);
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    setAvailable(true);
    void load(tab, tab === 'templates' ? q : '');
  }, [tab, load]);

  // Debounced template search
  useEffect(() => {
    if (tab !== 'templates') return;
    const t = setTimeout(() => void load('templates', q), 300);
    return () => clearTimeout(t);
  }, [q, tab, load]);

  const proxy = (u: string) => `/api/proxy?url=${encodeURIComponent(u)}`;

  const tabs: Array<{ id: CatTab; label: string }> = [
    { id: 'templates', label: 'Templates' },
    { id: 'fonts', label: 'Fonts' },
    { id: 'stickers', label: 'Stickers' },
    { id: 'manuals', label: 'Manuals' },
  ];

  return (
    <div className="space-y-3">
      <div className="grid grid-cols-4 gap-1">
        {tabs.map((t) => (
          <button
            key={t.id}
            type="button"
            onClick={() => setTab(t.id)}
            className={`py-1.5 text-[10px] font-medium rounded transition-colors ${
              tab === t.id ? 'bg-[#262932] text-white' : 'text-[#8e96a6] hover:text-[#eceef2]'
            }`}
          >
            {t.label}
          </button>
        ))}
      </div>

      {tab === 'templates' && (
        <div className="flex items-center gap-1.5 bg-[#111214] border border-[#262932] rounded px-2 py-1.5">
          <Search className="w-3.5 h-3.5 text-[#7f8796]" />
          <input
            value={q}
            onChange={(e) => setQ(e.target.value)}
            placeholder="Search templates…"
            className="bg-transparent outline-none text-[11px] text-[#eceef2] flex-1 min-w-0"
          />
        </div>
      )}

      {!available && (
        <div className="text-[11px] text-[#98a0ae] leading-snug">
          Catalogue unavailable — the scraper cache (`~/rea-data/scraper/fichero.sqlite3`) is missing.
        </div>
      )}

      {loading && available && <div className="text-[11px] text-[#98a0ae]">loading…</div>}

      {!loading && available && tab === 'templates' && (
        templates.length === 0 ? (
          <div className="text-[11px] text-[#98a0ae]">No templates.</div>
        ) : (
          <div className="grid grid-cols-2 gap-1.5">
            {templates.map((t) => (
              <button
                key={t.id}
                type="button"
                title={t.name || t.id}
                onClick={() => onInsertImage(t.preview_url ? proxy(t.preview_url) : '', t.name || String(t.id))}
                className="rounded-lg overflow-hidden bg-[#1e2026] border border-[#2b2e37] hover:border-[#3a3f4c] text-left"
              >
                {t.preview_url ? (
                  <img src={proxy(t.preview_url)} alt="" className="w-full h-16 object-contain bg-white" />
                ) : (
                  <div className="w-full h-16 flex items-center justify-center text-[10px] text-[#7f8796]">no preview</div>
                )}
                <div className="px-1.5 py-1 text-[10px] text-[#d5d9e2] truncate">{t.name || t.id}</div>
              </button>
            ))}
          </div>
        )
      )}

      {!loading && available && tab === 'fonts' && (
        fonts.length === 0 ? (
          <div className="text-[11px] text-[#98a0ae]">Font catalogue not cached.</div>
        ) : (
          <div className="grid grid-cols-2 gap-1.5">
            {fonts.slice(0, 60).map((f) => (
              <button
                key={f.id}
                type="button"
                title={f.name}
                onClick={() => f.cover && onInsertImage(proxy(f.cover), f.name || 'font')}
                className="rounded-lg overflow-hidden bg-[#1e2026] border border-[#2b2e37] hover:border-[#3a3f4c] text-left"
              >
                {f.cover ? (
                  <img src={proxy(f.cover)} alt="" className="w-full h-14 object-contain bg-white" />
                ) : (
                  <div className="w-full h-14 flex items-center justify-center text-[10px] text-[#7f8796]">no cover</div>
                )}
                <div className="px-1.5 py-1 text-[10px] text-[#d5d9e2] truncate">{f.name}</div>
              </button>
            ))}
          </div>
        )
      )}

      {!loading && available && tab === 'stickers' && (
        packs.length === 0 ? (
          <div className="text-[11px] text-[#98a0ae]">Sticker catalogue not cached.</div>
        ) : (
          <div className="space-y-2">
            {packs.slice(0, 12).map((p, pi) => (
              <div key={pi}>
                <div className="text-[10px] text-[#8e96a6] mb-1">{p.name}</div>
                <div className="grid grid-cols-3 gap-1.5">
                  {p.items.slice(0, 3).map((u, i) => (
                    <button
                      key={i}
                      type="button"
                      onClick={() => onInsertImage(proxy(u), p.name || 'sticker')}
                      className="rounded-lg overflow-hidden bg-[#1e2026] border border-[#2b2e37] hover:border-[#3a3f4c]"
                    >
                      <img src={proxy(u)} alt="" className="w-full h-12 object-contain bg-white" />
                    </button>
                  ))}
                </div>
              </div>
            ))}
          </div>
        )
      )}

      {!loading && available && tab === 'manuals' && (
        manuals.length === 0 ? (
          <div className="text-[11px] text-[#98a0ae]">No manuals cached.</div>
        ) : (
          <div className="space-y-1">
            {manuals.map((m) => (
              <div key={m.id} className="rounded px-2 py-1.5 bg-[#1e2026] border border-[#2b2e37] text-[11px] text-[#d5d9e2]">
                <div className="truncate">{m.title || m.file}</div>
                <div className="text-[10px] text-[#7f8796]">{m.type} · {m.lang}</div>
              </div>
            ))}
          </div>
        )
      )}

      <button
        type="button"
        onClick={() => void load(tab, tab === 'templates' ? q : '')}
        className="w-full py-1.5 rounded bg-[#111214] hover:bg-[#1e2026] border border-[#2b2e37] text-[10px] text-[#98a0ae] flex items-center justify-center gap-1"
      >
        <RefreshCw className="w-3 h-3" /> Reload
      </button>
      <p className="text-[10px] text-[#7f8796] leading-snug">
        Picking a template inserts its preview art as an image element (the vendor API exposes preview art only).
      </p>
    </div>
  );
};
