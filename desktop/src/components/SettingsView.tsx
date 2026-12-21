import { invoke } from "@tauri-apps/api/core";
import { useEffect, useRef, useState } from "react";
import { t } from "../i18n";
import { AppConfig, AppStatusSnapshot } from "../types";

interface Props {
  config: AppConfig;
  status: AppStatusSnapshot;
  availableDrives: string[];
  onSaveConfig: (next: AppConfig) => Promise<void>;
  onRemoveDevice: (certSha256: string) => Promise<void>;
}

type ClipboardActivity = "waiting" | "sent" | "received" | "phone_disabled" | "failed" | "windows_failed" | "skipped";
interface ClipboardStatus {
  supported: boolean;
  send: ClipboardActivity | null;
  receive: ClipboardActivity | null;
}

export function SettingsView({ config, status, availableDrives, onSaveConfig, onRemoveDevice }: Props) {
  const lang = config.language;
  const [pendingRemoval, setPendingRemoval] = useState<string | null>(null);
  const [removing, setRemoving] = useState(false);
  const [removeFailed, setRemoveFailed] = useState(false);
  const deviceToRemove = config.trusted_peers.find((peer) => peer.cert_sha256 === pendingRemoval);
  const removalDialog = useRef<HTMLDialogElement>(null);
  const [pausedUntil, setPausedUntil] = useState(0);
  const [pauseError, setPauseError] = useState(false);
  const paused = pausedUntil > Date.now();
  const [clipboardStatus, setClipboardStatus] = useState<ClipboardStatus | null>(null);

  useEffect(() => {
    void invoke<number>("get_clipboard_pause").then(setPausedUntil, () => setPauseError(true));
  }, []);

  useEffect(() => {
    if (!status.mounted) {
      setClipboardStatus(null);
      return;
    }
    let current = true;
    const read = () => {
      void invoke<ClipboardStatus>("get_clipboard_status").then((value) => {
        if (current) setClipboardStatus(value);
      }, () => {});
    };
    read();
    const timer = window.setInterval(read, 1000);
    return () => {
      current = false;
      window.clearInterval(timer);
    };
  }, [status.mounted, status.connected_peer_uuid]);

  useEffect(() => {
    if (!paused) return;
    const timer = window.setTimeout(() => setPausedUntil(0), pausedUntil - Date.now());
    return () => window.clearTimeout(timer);
  }, [paused, pausedUntil]);

  async function toggleClipboardPause() {
    try {
      setPausedUntil(await invoke<number>("set_clipboard_pause", { paused: !paused }));
      setPauseError(false);
    } catch {
      setPauseError(true);
    }
  }

  useEffect(() => {
    const dialog = removalDialog.current;
    if (dialog && !dialog.open) dialog.showModal();
  }, [deviceToRemove]);

  async function confirmRemoval(certSha256: string) {
    setRemoving(true);
    setRemoveFailed(false);
    try {
      await onRemoveDevice(certSha256);
      setPendingRemoval(null);
    } catch {
      setRemoveFailed(true);
    } finally {
      setRemoving(false);
    }
  }

  async function toggleAutostart(enabled: boolean) {
    await invoke("set_autostart", { enabled });
    await onSaveConfig({ ...config, start_with_windows: enabled });
  }

  return (
    <>
      <div className="card">
        <h3>{t(lang, "settings.general")}</h3>

        <div className="row">
          <label>{t(lang, "settings.language")}</label>
          <select
            className="select"
            value={config.language}
            onChange={(e) => onSaveConfig({ ...config, language: e.target.value })}
          >
            <option value="auto">{t(lang, "settings.langAuto")}</option>
            <option value="en">{t(lang, "settings.langEn")}</option>
            <option value="id">{t(lang, "settings.langId")}</option>
          </select>
        </div>

        <div className="row">
          <label>{t(lang, "settings.theme")}</label>
          <select
            className="select"
            value={config.theme}
            onChange={(e) => onSaveConfig({ ...config, theme: e.target.value })}
          >
            <option value="system">{t(lang, "settings.themeSystem")}</option>
            <option value="light">{t(lang, "settings.themeLight")}</option>
            <option value="dark">{t(lang, "settings.themeDark")}</option>
          </select>
        </div>

        <div className="row">
          <label>{t(lang, "settings.defaultDrive")}</label>
          <select
            className="select mono"
            value={config.default_drive_letter ?? ""}
            onChange={(e) =>
              onSaveConfig({ ...config, default_drive_letter: e.target.value || null })
            }
          >
            <option value="">{t(lang, "drive.letterAuto")}</option>
            {availableDrives.map((d) => (
              <option key={d} value={d}>
                {d}\
              </option>
            ))}
          </select>
        </div>

        <label className="row" style={{ cursor: "pointer" }}>
          <span>{t(lang, "settings.autoMount")}</span>
          <input
            type="checkbox"
            checked={config.auto_mount}
            onChange={(e) => onSaveConfig({ ...config, auto_mount: e.target.checked })}
          />
        </label>

        <label className="row" style={{ cursor: "pointer" }}>
          <span>{t(lang, "settings.readOnly")}
              {status.mounted && <small className="muted" style={{ display: "block" }}>{t(lang, "settings.readOnlyHint")}</small>}
            </span>
          <input
            type="checkbox"
            disabled={status.mounted}
              checked={config.read_only}
            onChange={(e) => onSaveConfig({ ...config, read_only: e.target.checked })}
          />
        </label>

        <label className="row" style={{ cursor: "pointer" }}>
          <span>{t(lang, "settings.minimizeTray")}</span>
          <input
            type="checkbox"
            checked={config.minimize_to_tray}
            onChange={(e) => onSaveConfig({ ...config, minimize_to_tray: e.target.checked })}
          />
        </label>

        <label className="row" style={{ cursor: "pointer" }}>
          <span>{t(lang, "settings.startWindows")}</span>
          <input
            type="checkbox"
            checked={config.start_with_windows}
            onChange={(e) => toggleAutostart(e.target.checked)}
          />
        </label>

        <div className="row">
          <span>{t(lang, "settings.winfsp")}</span>
          <span className={`badge ${status.winfsp_installed ? "ok" : "warn"}`}>
            {status.winfsp_installed
              ? t(lang, "settings.winfspInstalled")
              : t(lang, "settings.winfspMissing")}
          </span>
        </div>
        <p className="muted">WinFsp - Windows File System Proxy, Copyright (C) Bill Zissimopoulos</p>
        <button className="btn" onClick={() => invoke("open_winfsp_source")}>
          {t(lang, "settings.winfspSource")}
        </button>
      </div>

      <div className="card">
        <h3>{t(lang, "clipboard.title")}</h3>
        <p className="muted">{t(lang, "clipboard.hint")}</p>
        {status.mounted && clipboardStatus?.supported === false && (
          <p role="status">{t(lang, "clipboard.unsupported")}</p>
        )}
        <label className="row">
          <span>{t(lang, "clipboard.send")}
            {config.clipboard_send && !paused && clipboardStatus?.supported && (
              <small className="muted" style={{ display: "block" }}>{t(lang, `clipboard.state.${clipboardStatus.send ?? "waiting"}`)}</small>
            )}
          </span>
          <input type="checkbox" checked={config.clipboard_send}
            onChange={(event) => onSaveConfig({ ...config, clipboard_send: event.target.checked })} />
        </label>
        <label className="row">
          <span>{t(lang, "clipboard.receive")}
            {config.clipboard_receive && !paused && clipboardStatus?.supported && (
              <small className="muted" style={{ display: "block" }}>{t(lang, `clipboard.state.${clipboardStatus.receive ?? "waiting"}`)}</small>
            )}
          </span>
          <input type="checkbox" checked={config.clipboard_receive}
            onChange={(event) => onSaveConfig({ ...config, clipboard_receive: event.target.checked })} />
        </label>
        {config.clipboard_receive && <p className="muted">{t(lang, "clipboard.historyHint")}</p>}
        <div className="row">
          <button className="btn" onClick={toggleClipboardPause}>
            {t(lang, paused ? "clipboard.resume" : "clipboard.pause")}
          </button>
          {paused && <span role="status">{t(lang, "clipboard.paused")}</span>}
          {pauseError && <span role="alert">{t(lang, "clipboard.pauseError")}</span>}
        </div>
      </div>

      <div className="card">
        <h3>{t(lang, "settings.pairedDevices")}</h3>
        {config.trusted_peers.length === 0 ? (
          <div className="muted">{t(lang, "settings.noPaired")}</div>
        ) : (
          config.trusted_peers.map((peer) => (
            <div key={peer.cert_sha256} className="row">
              <div>
                <div>{peer.name}</div>
                <div className="muted mono">
                  {peer.last_ip}:{peer.last_port} · {peer.cert_sha256.slice(0, 12)}…
                </div>
              </div>
              <button
                className="btn btn-danger"
                disabled={removing}
                onClick={() => {
                  setRemoveFailed(false);
                  setPendingRemoval(peer.cert_sha256);
                }}
              >
                {t(lang, "settings.removeDevice")}
              </button>
            </div>
          ))
        )}
        {deviceToRemove && (
          <dialog
            className="modal-card remove-device-dialog"
            ref={removalDialog}
            aria-labelledby="remove-device-title"
            aria-describedby="remove-device-description"
            onCancel={(event) => {
              event.preventDefault();
              if (!removing) setPendingRemoval(null);
            }}
          >
            <h3 id="remove-device-title">{t(lang, "settings.removeDevice")}</h3>
            <p id="remove-device-description">{t(lang, "settings.removeDeviceConfirm", { device: deviceToRemove.name })}</p>
            {removeFailed && (
              <p role="alert" style={{ color: "var(--status-error)" }}>{t(lang, "settings.removeDeviceFailed")}</p>
            )}
            <div className="row-wrap">
              <button className="btn" autoFocus disabled={removing} onClick={() => setPendingRemoval(null)}>
                {t(lang, "pair.cancel")}
              </button>
              <button className="btn btn-danger" disabled={removing} onClick={() => confirmRemoval(deviceToRemove.cert_sha256)}>
                {t(lang, "settings.removeDevice")}
              </button>
            </div>
          </dialog>
        )}
      </div>
    </>
  );
}
