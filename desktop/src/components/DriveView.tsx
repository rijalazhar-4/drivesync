import { useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import { BatteryCharging, FolderOpen, HardDrive, Plus, ShieldAlert, Unplug } from "lucide-react";
import { t } from "../i18n";
import { AppConfig, AppStatusSnapshot } from "../types";

interface Props {
  config: AppConfig;
  status: AppStatusSnapshot;
  availableDrives: string[];
  onOpenPair: () => void;
  onStatusUpdated: (st: AppStatusSnapshot) => void;
}

function formatBytes(bytes: number): string {
  if (bytes >= 1073741824) return `${(bytes / 1073741824).toFixed(1)} GB`;
  if (bytes >= 1048576) return `${(bytes / 1048576).toFixed(1)} MB`;
  if (bytes >= 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${bytes} B`;
}

export function DriveView({ config, status, availableDrives, onOpenPair, onStatusUpdated }: Props) {
  const lang = config.language;
  const [selectedUuid, setSelectedUuid] = useState<string>(
    status.connected_peer_uuid ?? config.trusted_peers[0]?.uuid ?? "",
  );
  const [chosenDrive, setChosenDrive] = useState<string>(config.default_drive_letter ?? "");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const issue = status.error;
  const message = issue === "delete_failed" || issue === "save_failed" ||
    issue === "permission_revoked" || issue === "server_stopping"
      ? t(lang, `error.${issue}`) : issue;

  const activePeer =
    config.trusted_peers.find((p) => p.uuid === selectedUuid) ?? config.trusted_peers[0] ?? null;

  async function handleMount() {
    if (!activePeer) return;
    setBusy(true);
    setError(null);
    try {
      const next = await invoke<AppStatusSnapshot>("mount_device", {
        peerUuid: activePeer.uuid,
        ipOverride: null,
        portOverride: null,
        driveLetter: chosenDrive || null,
      });
      onStatusUpdated(next);
    } catch (e) {
      setError(String(e));
    } finally {
      setBusy(false);
    }
  }

  async function handleUnmount() {
    setBusy(true);
    setError(null);
    try {
      const next = await invoke<AppStatusSnapshot>("unmount_device");
      onStatusUpdated(next);
    } finally {
      setBusy(false);
    }
  }

  const total = status.storage_total ?? 0;
  const avail = status.storage_available ?? 0;
  const used = Math.max(0, total - avail);
  const pct = total > 0 ? Math.min(100, Math.round((used / total) * 100)) : 0;

  return (
    <>
      {!status.winfsp_installed && (
        <div className="card banner-warn">
          <div>
            <strong>{t(lang, "banner.winfsp.title")}</strong>
            <div className="muted">{t(lang, "banner.winfsp.desc")}</div>
          </div>
          <button className="btn btn-primary" onClick={() => invoke("open_winfsp_download")}>
            {t(lang, "banner.winfsp.action")}
          </button>
        </div>
      )}

      {config.trusted_peers.length === 0 ? (
        <div className="card">
          <h3>{t(lang, "drive.empty.title")}</h3>
          <p className="muted">{t(lang, "drive.empty.desc")}</p>
          <div>
            <button className="btn btn-primary" onClick={onOpenPair}>
              <Plus size={15} /> {t(lang, "drive.pairNew")}
            </button>
          </div>
        </div>
      ) : (
        <>
          {config.trusted_peers.length > 1 && (
            <div className="row-wrap">
              {config.trusted_peers.map((p) => (
                <button
                  key={p.uuid}
                  className={`btn ${activePeer?.uuid === p.uuid ? "btn-primary" : ""}`}
                  onClick={() => setSelectedUuid(p.uuid)}
                >
                  {p.name}
                </button>
              ))}
            </div>
          )}

          {activePeer && (
            <div className="card">
              <div className="row">
                <div>
                  <h3 style={{ fontSize: 16 }}>{activePeer.name}</h3>
                  <div className="muted mono">
                    {status.mounted && status.connected_ip
                      ? status.connected_ip
                      : `${activePeer.last_ip}:${activePeer.last_port}`}
                  </div>
                </div>
                <div className="row-wrap">
                  {status.effective_readonly && (
                    <span className="badge warn">
                      <ShieldAlert size={13} /> {t(lang, "status.readonly")}
                    </span>
                  )}
                  <span className={`badge ${status.mounted ? "ok" : ""}`}>
                    {status.mounted && status.drive_letter
                      ? t(lang, "status.mounted", { drive: `${status.drive_letter}\\` })
                      : t(lang, "status.disconnected")}
                  </span>
                </div>
              </div>

              {status.mounted && (
                <>
                  <div className="row muted">
                    <span>
                      {t(lang, "drive.storage")}:{" "}
                      {t(lang, "drive.storageDetail", {
                        used: formatBytes(used),
                        total: formatBytes(total),
                        free: formatBytes(avail),
                      })}
                    </span>
                    {status.battery_pct !== null && (
                      <span className="row-wrap" style={{ gap: 4 }}>
                        <BatteryCharging size={14} />
                        {t(lang, "drive.battery", { pct: status.battery_pct })}
                        {status.is_charging ? ` (${t(lang, "drive.charging")})` : ""}
                      </span>
                    )}
                  </div>
                  <div className="progress-track">
                    <div className="progress-fill" style={{ width: `${pct}%` }} />
                  </div>
                  <div className="muted mono">
                    {t(lang, "drive.speed", {
                      read: formatBytes(status.read_bytes_per_sec),
                      write: formatBytes(status.write_bytes_per_sec),
                    })}
                  </div>
                </>
              )}

              {!status.mounted && (
                <div className="row">
                  <label className="muted">{t(lang, "drive.letter")}</label>
                  <select
                    className="select mono"
                    value={chosenDrive}
                    onChange={(e) => setChosenDrive(e.target.value)}
                  >
                    <option value="">{t(lang, "drive.letterAuto")}</option>
                    {availableDrives.map((d) => (
                      <option key={d} value={d}>
                        {d}\
                      </option>
                    ))}
                  </select>
                </div>
              )}

              {(error || status.error) && (
                <div style={{ color: "var(--status-error)", fontSize: 12 }}>
                  {error ?? message}
                </div>
              )}

              <div className="row-wrap">
                {status.mounted ? (
                  <>
                    <button
                      className="btn btn-primary"
                      onClick={() =>
                        status.drive_letter &&
                        invoke("open_in_explorer", { driveLetter: status.drive_letter })
                      }
                    >
                      <FolderOpen size={15} /> {t(lang, "drive.openExplorer")}
                    </button>
                    <button className="btn" disabled={busy} onClick={handleUnmount}>
                      <Unplug size={15} /> {t(lang, "drive.unmount")}
                    </button>
                  </>
                ) : (
                  <button
                    className="btn btn-primary"
                    disabled={busy || !status.winfsp_installed}
                    onClick={handleMount}
                  >
                    <HardDrive size={15} /> {busy ? t(lang, "drive.mounting") : t(lang, "drive.mount")}
                  </button>
                )}
              </div>
            </div>
          )}

          <div>
            <button className="btn" onClick={onOpenPair}>
              <Plus size={15} /> {t(lang, "drive.pairNew")}
            </button>
          </div>
        </>
      )}
    </>
  );
}
