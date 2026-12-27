//! Per-session HTTP keep-alive. There is no HTTP response cache, cookie jar,
//! default authorization header or global singleton. Each worker constructs
//! and validates its own request; only the runtime and sockets are shared.
use reqwest::{redirect::Policy, Client, ClientBuilder};
use std::{
    sync::{Arc, OnceLock},
    time::Duration,
};
use tokio::runtime::Runtime;

// Each owner has two policies: normal / IPv4-only for cloud, catalog / raw
// audio for the NAS. A new owner starts with independent empty slots.
#[derive(Clone, Default)]
pub(super) struct Connections(Arc<[OnceLock<Connection>; 2]>);

struct Connection {
    client: Client,
    runtime: Option<Runtime>,
}

impl Drop for Connection {
    fn drop(&mut self) {
        // Never wait for blocking DNS work on the window thread.
        if let Some(runtime) = self.runtime.take() {
            runtime.shutdown_background();
        }
    }
}

impl Connections {
    pub(super) fn get(
        &self,
        alternate: bool,
        configure: impl FnOnce(ClientBuilder) -> ClientBuilder,
    ) -> Result<(&Runtime, &Client), ()> {
        let slot = &self.0[alternate as usize];
        if slot.get().is_none() {
            let runtime = tokio::runtime::Builder::new_current_thread()
                .enable_all()
                .build()
                .map_err(|_| ())?;
            let client = {
                let _guard = runtime.enter();
                configure(Client::builder())
                    .no_proxy()
                    .redirect(Policy::none())
                    .retry(reqwest::retry::never())
                    .pool_max_idle_per_host(2)
                    .pool_idle_timeout(Duration::from_secs(30))
                    .build()
                    .map_err(|_| ())?
            };
            // Simultaneous first callers may race; they use the same winner.
            let _ = slot.set(Connection {
                client,
                runtime: Some(runtime),
            });
        }
        let connection = slot.get().ok_or(())?;
        Ok((connection.runtime.as_ref().ok_or(())?, &connection.client))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn independent_workers_send_two_requests_over_one_socket() {
        use std::{
            io::{BufRead, BufReader, Write},
            net::TcpListener,
            thread,
        };

        // The fixture accepts exactly one connection. The response changes,
        // so a cached response cannot make this test pass.
        let server = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let url = format!("http://{}/fixture", server.local_addr().unwrap());
        let fixture = thread::spawn(move || {
            let (mut socket, _) = server.accept().unwrap();
            socket
                .set_read_timeout(Some(Duration::from_secs(5)))
                .unwrap();
            for value in [1, 2] {
                let mut input = BufReader::new(&socket);
                let mut line = String::new();
                loop {
                    line.clear();
                    assert!(input.read_line(&mut line).unwrap() > 0);
                    if line == "\r\n" {
                        break;
                    }
                }
                write!(
                    socket,
                    "HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\n{value}"
                )
                .unwrap();
            }
        });
        let owner = Connections::default();
        for value in ["1", "2"] {
            let handle = owner.clone();
            let request = url.clone();
            let body = thread::spawn(move || {
                let (runtime, client) = handle
                    .get(false, |c| c.http1_only().timeout(Duration::from_secs(5)))
                    .unwrap();
                runtime.block_on(async {
                    client
                        .get(request)
                        .send()
                        .await
                        .unwrap()
                        .text()
                        .await
                        .unwrap()
                })
            })
            .join()
            .unwrap();
            assert_eq!(body, value);
        }
        fixture.join().unwrap();
    }

    #[test]
    fn clones_share_only_one_policy_and_one_owner() {
        let owner = Connections::default();
        let worker = owner.clone();
        let (runtime, client) = owner.get(false, |c| c).unwrap();
        let (reused, next) = worker.get(false, |_| panic!("rebuilt client")).unwrap();
        assert!(std::ptr::eq(runtime, reused));
        assert!(std::ptr::eq(client, next));
        let (_, other_policy) = owner.get(true, |c| c).unwrap();
        assert!(!std::ptr::eq(client, other_policy));
        let next_owner = Connections::default();
        let (_, other_owner) = next_owner.get(false, |c| c).unwrap();
        assert!(!std::ptr::eq(client, other_owner));
    }
}
