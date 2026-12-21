import { useEffect, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import { RefreshCw } from "lucide-react";
import { t } from "../i18n";
import { DiscoveredDevice, TrustedPeer } from "../types";

interface Props {
  lang: string;
  onClose: () => void;
  onPaired: (peer: TrustedPeer) => void;
}

export function PairModal({ lang, onClose, onPaired }: Props) {
  const [devices, setDevices] = useState<DiscoveredDevice[]>([]);
  const [ip, setIp] = useState("");
  const [port, setPort] = useState("47832");
  const [pin, setPin] = useState("");
  const [sas, setSas] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [scanning, setScanning] = useState(false);
  const [error, setError] = useState<string | null>(null);

  async function scan() {
    setScanning(true);
    try {
      setDevices(await invoke<DiscoveredDevice[]>("trigger_discovery_scan"));
    } catch {
      setDevices([]);
    } finally {
      setScanning(false);
    }
  }

  useEffect(() => {
    scan();
    const unlistenPromise = listen<string>("pairing-sas", (ev) => {
      setSas(ev.payload);
    });
    return () => {
      unlistenPromise.then((u) => u());
    };
  }, []);

  async function handlePair() {
    setBusy(true);
    setError(null);
    setSas(null);
    try {
      const peer = await invoke<TrustedPeer>("pair_device", {
        ip: ip.trim(),
        port: Number(port) || 47832,
        pin: pin.trim(),
      });
      onPaired(peer);
    } catch (raw) {
      setSas(null);
      try {
        const parsed = JSON.parse(String(raw));
        if (parsed.reason === "pairing_closed") {
          setError(t(lang, "pair.err.closed"));
        } else if (parsed.reason === "invalid_pin") {
          setError(t(lang, "pair.err.invalidPin", { left: parsed.attempts_left ?? 0 }));
        } else if (parsed.reason === "locked") {
          setError(t(lang, "pair.err.locked"));
        } else if (parsed.reason === "rejected") {
          setError(t(lang, "pair.err.rejected"));
        } else if (parsed.reason === "timeout") {
          setError(t(lang, "pair.err.timeout"));
        } else {
          setError(parsed.message ?? String(raw));
        }
      } catch {
        setError(String(raw));
      }
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="modal-backdrop">
      <div className="modal-card">
        <div className="row">
          <h3>{t(lang, "pair.title")}</h3>
          <button className="btn" onClick={scan} disabled={busy || scanning}>
            <RefreshCw size={13} /> {t(lang, "pair.refresh")}
          </button>
        </div>

        {sas ? (
          <>
            <h4>{t(lang, "pair.sasTitle")}</h4>
            <p className="muted">{t(lang, "pair.sasHint")}</p>
            <div className="sas-box mono">{sas.slice(0, 3)} {sas.slice(3)}</div>
          </>
        ) : (
          <>
            <div className="muted">{t(lang, "pair.discovered")}</div>
            {devices.length === 0 ? (
              <div className="muted" role="status">{t(lang, scanning ? "pair.scanning" : "pair.noneFound")}</div>
            ) : (
              <div className="row-wrap">
                {devices.map((d) => (
                  <button
                    key={d.id}
                    className={`btn ${ip === d.ip ? "btn-primary" : ""}`}
                    onClick={() => {
                      setIp(d.ip);
                      setPort(String(d.port));
                    }}
                  >
                    {d.name} <span className="mono">({d.ip})</span>
                  </button>
                ))}
              </div>
            )}

            <div className="row">
              <div style={{ flex: 2, display: "flex", flexDirection: "column", gap: 4 }}>
                <label className="muted">{t(lang, "pair.ip")}</label>
                <input
                  className="input mono"
                  value={ip}
                  onChange={(e) => setIp(e.target.value)}
                  placeholder="192.168.1.50"
                />
              </div>
              <div style={{ flex: 1, display: "flex", flexDirection: "column", gap: 4 }}>
                <label className="muted">{t(lang, "pair.port")}</label>
                <input
                  className="input mono"
                  value={port}
                  onChange={(e) => setPort(e.target.value.replace(/\D/g, ""))}
                />
              </div>
            </div>

            <div style={{ display: "flex", flexDirection: "column", gap: 4 }}>
              <label className="muted">{t(lang, "pair.pin")}</label>
              <input
                className="input mono"
                value={pin}
                maxLength={6}
                onChange={(e) => setPin(e.target.value.replace(/\D/g, ""))}
                placeholder="123456"
              />
            </div>
          </>
        )}

        {error && <div style={{ color: "var(--status-error)", fontSize: 12 }}>{error}</div>}

        <div className="row" style={{ justifyContent: "flex-end" }}>
          <button className="btn" onClick={onClose}>
            {t(lang, "pair.cancel")}
          </button>
          {!sas && (
            <button
              className="btn btn-primary"
              disabled={busy || !ip.trim() || pin.length !== 6}
              onClick={handlePair}
            >
              {t(lang, "pair.submit")}
            </button>
          )}
        </div>
      </div>
    </div>
  );
}
