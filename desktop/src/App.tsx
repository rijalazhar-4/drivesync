import { useEffect, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import { HardDrive, Settings } from "lucide-react";
import { DriveView } from "./components/DriveView";
import { PairModal } from "./components/PairModal";
import { SettingsView } from "./components/SettingsView";
import { t } from "./i18n";
import { AppConfig, AppStatusSnapshot } from "./types";

export function App() {
  const [tab, setTab] = useState<"drive" | "settings">("drive");
  const [config, setConfig] = useState<AppConfig | null>(null);
  const [status, setStatus] = useState<AppStatusSnapshot | null>(null);
  const [drives, setDrives] = useState<string[]>([]);
  const [showPair, setShowPair] = useState(false);

  async function reload() {
    const [cfg, st, dr] = await Promise.all([
      invoke<AppConfig>("get_config"),
      invoke<AppStatusSnapshot>("get_app_state"),
      invoke<string[]>("list_available_drives"),
    ]);
    setConfig(cfg);
    setStatus(st);
    setDrives(dr);
  }

  useEffect(() => {
    reload();
    const unlistenPromise = listen<AppStatusSnapshot>("status-changed", (ev) => {
      setStatus(ev.payload);
    });
    return () => {
      unlistenPromise.then((u) => u());
    };
  }, []);

  useEffect(() => {
    if (config) {
      document.documentElement.setAttribute("data-theme", config.theme);
    }
  }, [config?.theme]);

  if (!config || !status) return null;
  const lang = config.language;

  async function saveConfig(next: AppConfig) {
    await invoke("update_config", { newConfig: next });
    setConfig((current) => current && { ...next, trusted_peers: current.trusted_peers });
  }

  async function handleRemoveDevice(certSha256: string) {
    const next = await invoke<AppConfig>("unpair_device", { certSha256 });
    setConfig(next);
    void invoke<string[]>("list_available_drives").then(setDrives, () => {});
  }

  return (
    <div className="app-shell">
      <aside className="sidebar">
        <div className="brand">
          <HardDrive size={18} color="var(--accent-primary)" />
          <span>DriveSync</span>
        </div>
        <button
          className={`nav-btn ${tab === "drive" ? "active" : ""}`}
          onClick={() => setTab("drive")}
        >
          <HardDrive size={15} />
          <span>{t(lang, "nav.drive")}</span>
        </button>
        <button
          className={`nav-btn ${tab === "settings" ? "active" : ""}`}
          onClick={() => setTab("settings")}
        >
          <Settings size={15} />
          <span>{t(lang, "nav.settings")}</span>
        </button>
        <div className="sidebar-footer">
          <span className={`dot ${status.mounted ? "connected" : ""}`} />
          <span>
            {status.mounted && status.drive_letter
              ? t(lang, "status.mounted", { drive: `${status.drive_letter}\\` })
              : t(lang, "status.disconnected")}
          </span>
        </div>
      </aside>

      <main className="main-content">
        {tab === "drive" && (
          <DriveView
            config={config}
            status={status}
            availableDrives={drives}
            onOpenPair={() => setShowPair(true)}
            onStatusUpdated={setStatus}
          />
        )}
        {tab === "settings" && (
          <SettingsView
            config={config}
            status={status}
            availableDrives={drives}
            onSaveConfig={saveConfig}
            onRemoveDevice={handleRemoveDevice}
          />
        )}
      </main>

      {showPair && (
        <PairModal
          lang={lang}
          onClose={() => setShowPair(false)}
          onPaired={async () => {
            setShowPair(false);
            await reload();
          }}
        />
      )}
    </div>
  );
}
