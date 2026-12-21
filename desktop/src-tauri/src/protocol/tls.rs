use crate::protocol::frame::sha256_hex;
use rcgen::{CertificateParams, DistinguishedName, DnType, KeyPair, PKCS_ECDSA_P256_SHA256};
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::{verify_tls12_signature, verify_tls13_signature, WebPkiSupportedAlgorithms};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer, ServerName, UnixTime};
use rustls::{ClientConfig, DigitallySignedStruct, SignatureScheme};
use std::fs;
use std::path::Path;
use std::sync::{Arc, Mutex, OnceLock};

static CRYPTO_INIT: OnceLock<()> = OnceLock::new();

pub fn ensure_crypto_provider() {
    CRYPTO_INIT.get_or_init(|| {
        let _ = rustls::crypto::aws_lc_rs::default_provider().install_default();
    });
}

#[derive(Clone)]
pub struct DeviceIdentity {
    pub cert_der: Vec<u8>,
    pub key_der: Vec<u8>,
    pub fingerprint_sha256: String,
}

impl DeviceIdentity {
    pub fn load_or_create(identity_dir: &Path, device_uuid: &str) -> Result<Self, String> {
        fs::create_dir_all(identity_dir).map_err(|e| format!("create identity dir: {e}"))?;
        let key_path = identity_dir.join("private_key.pkcs8");
        let cert_path = identity_dir.join("device_cert.der");

        if key_path.exists() && cert_path.exists() {
            if let (Ok(key_der), Ok(cert_der)) = (fs::read(&key_path), fs::read(&cert_path)) {
                if !key_der.is_empty() && !cert_der.is_empty() {
                    let fp = sha256_hex(&cert_der);
                    return Ok(Self {
                        cert_der,
                        key_der,
                        fingerprint_sha256: fp,
                    });
                }
            }
        }

        let key_pair = KeyPair::generate_for(&PKCS_ECDSA_P256_SHA256)
            .map_err(|e| format!("generate P-256 key: {e}"))?;
        let mut params = CertificateParams::new(vec!["drivesync.local".to_string()])
            .map_err(|e| format!("cert params: {e}"))?;
        let mut dn = DistinguishedName::new();
        dn.push(DnType::CommonName, format!("DriveSync-{device_uuid}"));
        params.distinguished_name = dn;
        let cert = params
            .self_signed(&key_pair)
            .map_err(|e| format!("self-sign cert: {e}"))?;

        let cert_der = cert.der().to_vec();
        let key_der = key_pair.serialize_der();
        fs::write(&key_path, &key_der).map_err(|e| format!("write key: {e}"))?;
        fs::write(&cert_path, &cert_der).map_err(|e| format!("write cert: {e}"))?;
        let fingerprint_sha256 = sha256_hex(&cert_der);
        Ok(Self {
            cert_der,
            key_der,
            fingerprint_sha256,
        })
    }

    pub fn client_cert_chain(&self) -> Vec<CertificateDer<'static>> {
        vec![CertificateDer::from(self.cert_der.clone())]
    }

    pub fn client_private_key(&self) -> PrivateKeyDer<'static> {
        PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(self.key_der.clone()))
    }
}

#[derive(Debug)]
struct PinnedCertVerifier {
    expected_sha256: String,
    algs: WebPkiSupportedAlgorithms,
}

impl ServerCertVerifier for PinnedCertVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, rustls::Error> {
        let actual = sha256_hex(end_entity.as_ref());
        if actual.eq_ignore_ascii_case(&self.expected_sha256) {
            Ok(ServerCertVerified::assertion())
        } else {
            Err(rustls::Error::InvalidCertificate(
                rustls::CertificateError::UnknownIssuer,
            ))
        }
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        verify_tls12_signature(message, cert, dss, &self.algs)
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        verify_tls13_signature(message, cert, dss, &self.algs)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.algs.supported_schemes()
    }
}

#[derive(Debug)]
struct PairingCaptureVerifier {
    captured_der: Arc<Mutex<Option<Vec<u8>>>>,
    algs: WebPkiSupportedAlgorithms,
}

impl ServerCertVerifier for PairingCaptureVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, rustls::Error> {
        if let Ok(mut guard) = self.captured_der.lock() {
            *guard = Some(end_entity.as_ref().to_vec());
        }
        Ok(ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        verify_tls12_signature(message, cert, dss, &self.algs)
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        verify_tls13_signature(message, cert, dss, &self.algs)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.algs.supported_schemes()
    }
}

pub fn build_authenticated_tls_config(
    identity: &DeviceIdentity,
    expected_peer_sha256: &str,
) -> Result<Arc<ClientConfig>, String> {
    ensure_crypto_provider();
    let algs = rustls::crypto::aws_lc_rs::default_provider().signature_verification_algorithms;
    let verifier = Arc::new(PinnedCertVerifier {
        expected_sha256: expected_peer_sha256.to_lowercase(),
        algs,
    });
    let cfg = ClientConfig::builder_with_provider(Arc::new(rustls::crypto::aws_lc_rs::default_provider()))
        .with_protocol_versions(&[&rustls::version::TLS13])
        .map_err(|e| format!("TLS 1.3: {e}"))?
        .dangerous()
        .with_custom_certificate_verifier(verifier)
        .with_client_auth_cert(identity.client_cert_chain(), identity.client_private_key())
        .map_err(|e| format!("client auth cert: {e}"))?;
    Ok(Arc::new(cfg))
}

pub fn build_pairing_tls_config(
    identity: &DeviceIdentity,
    captured_peer_der: Arc<Mutex<Option<Vec<u8>>>>,
) -> Result<Arc<ClientConfig>, String> {
    ensure_crypto_provider();
    let algs = rustls::crypto::aws_lc_rs::default_provider().signature_verification_algorithms;
    let verifier = Arc::new(PairingCaptureVerifier {
        captured_der: captured_peer_der,
        algs,
    });
    let cfg = ClientConfig::builder_with_provider(Arc::new(rustls::crypto::aws_lc_rs::default_provider()))
        .with_protocol_versions(&[&rustls::version::TLS13])
        .map_err(|e| format!("TLS 1.3: {e}"))?
        .dangerous()
        .with_custom_certificate_verifier(verifier)
        .with_client_auth_cert(identity.client_cert_chain(), identity.client_private_key())
        .map_err(|e| format!("client auth cert: {e}"))?;
    Ok(Arc::new(cfg))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn builds_tls13_client_configs() {
        let dir = std::env::temp_dir().join(format!("drivesync-tls-test-{}", uuid::Uuid::new_v4()));
        let id = DeviceIdentity::load_or_create(&dir, "test-uuid").unwrap();
        assert_eq!(id.fingerprint_sha256.len(), 64);
        assert!(build_authenticated_tls_config(&id, &id.fingerprint_sha256).is_ok());
        let cap = Arc::new(Mutex::new(None));
        assert!(build_pairing_tls_config(&id, cap).is_ok());
        let _ = fs::remove_dir_all(&dir);
    }
}
