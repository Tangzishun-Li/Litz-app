//! Shared by the two private, self-signed channels. All other sites use
//! ordinary certificate authorities. Never add this anchor to the system.
use rustls::{
    client::{
        danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier},
        WebPkiServerVerifier,
    },
    crypto::{self, CryptoProvider},
    pki_types::{CertificateDer, ServerName, UnixTime},
    CertificateError, ClientConfig, DigitallySignedStruct, Error, RootCertStore, SignatureScheme,
};
use sha2::{Digest, Sha256};
use std::{net::Ipv4Addr, sync::Arc};
use x509_parser::prelude::{FromDer, X509Certificate};

struct Pin {
    ip: Ipv4Addr,
    digest: [u8; 32],
    provider: Arc<CryptoProvider>,
}

impl std::fmt::Debug for Pin {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("LitzPinnedLeaf")
    }
}

impl ServerCertVerifier for Pin {
    fn verify_server_cert(
        &self,
        leaf: &CertificateDer<'_>,
        intermediates: &[CertificateDer<'_>],
        name: &ServerName<'_>,
        ocsp: &[u8],
        now: UnixTime,
    ) -> Result<ServerCertVerified, Error> {
        let denied = || Error::InvalidCertificate(CertificateError::ApplicationVerificationFailure);
        let expected = ServerName::IpAddress(std::net::IpAddr::V4(self.ip).into());
        if name != &expected
            || !intermediates.is_empty()
            || <[u8; 32]>::from(Sha256::digest(leaf.as_ref())) != self.digest
        {
            return Err(denied());
        }
        let (extra, cert) = X509Certificate::from_der(leaf.as_ref()).map_err(|_| denied())?;
        if !extra.is_empty()
            || cert.subject() != cert.issuer()
            || cert.verify_signature(None).is_err()
        {
            return Err(denied());
        }
        // WebPKI still checks IP subjectAltName, server EKU, validity period,
        // chain and allowed algorithms against this one exact leaf.
        let mut roots = RootCertStore::empty();
        roots.add(leaf.clone().into_owned()).map_err(|_| denied())?;
        WebPkiServerVerifier::builder_with_provider(Arc::new(roots), self.provider.clone())
            .build()
            .map_err(|_| denied())?
            .verify_server_cert(leaf, &[], name, ocsp, now)
    }

    fn verify_tls12_signature(
        &self,
        msg: &[u8],
        leaf: &CertificateDer<'_>,
        sig: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        crypto::verify_tls12_signature(
            msg,
            leaf,
            sig,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn verify_tls13_signature(
        &self,
        msg: &[u8],
        leaf: &CertificateDer<'_>,
        sig: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        crypto::verify_tls13_signature(
            msg,
            leaf,
            sig,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.provider
            .signature_verification_algorithms
            .supported_schemes()
    }
}

pub(crate) fn pinned(ip: Ipv4Addr, digest: [u8; 32]) -> Result<ClientConfig, &'static str> {
    let provider = Arc::new(crypto::ring::default_provider());
    let pin = Arc::new(Pin {
        ip,
        digest,
        provider: provider.clone(),
    });
    let mut config = ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .map_err(|_| "当前系统无法建立安全连接。")?
        .dangerous()
        .with_custom_certificate_verifier(pin)
        .with_no_client_auth();
    config.resumption = rustls::client::Resumption::disabled();
    config.enable_early_data = false;
    Ok(config)
}
