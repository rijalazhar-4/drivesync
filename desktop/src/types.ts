export interface TrustedPeer {
  uuid: string;
  name: string;
  cert_sha256: string;
  last_ip: string;
  last_port: number;
  paired_at_ms: number;
}

export interface AppConfig {
  device_uuid: string;
  device_name: string;
  trusted_peers: TrustedPeer[];
  default_drive_letter: string | null;
  auto_mount: boolean;
  clipboard_send: boolean;
  clipboard_receive: boolean;
  read_only: boolean;
  language: string;
  theme: string;
  minimize_to_tray: boolean;
  start_with_windows: boolean;
}

export interface AppStatusSnapshot {
  winfsp_installed: boolean;
  mounted: boolean;
  drive_letter: string | null;
  connected_peer_uuid: string | null;
  connected_peer_name: string | null;
  connected_ip: string | null;
  battery_pct: number | null;
  is_charging: boolean | null;
  storage_total: number | null;
  storage_available: number | null;
  read_bytes_per_sec: number;
  write_bytes_per_sec: number;
  effective_readonly: boolean;
  error: string | null;
}

export interface DiscoveredDevice {
  id: string;
  name: string;
  ip: string;
  port: number;
  source: string;
  last_seen_ms: number;
}
