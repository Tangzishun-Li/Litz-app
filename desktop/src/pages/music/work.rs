//! Completion channels are private to one request. Replacing a request
//! disconnects its old channel, including late results after an account switch.
use std::sync::{
    atomic::{AtomicBool, Ordering},
    mpsc::{self, Receiver, TryRecvError},
    Arc,
};

pub(super) type Outcome<T> = Result<T, &'static str>;
pub(super) const CANCELLED: &str = "操作已取消";

#[derive(Clone, Default)]
pub(super) struct Stop(Arc<AtomicBool>);
impl Stop {
    pub fn check(&self) -> Outcome<()> {
        if self.0.load(Ordering::Acquire) {
            Err(CANCELLED)
        } else {
            Ok(())
        }
    }
    pub fn cancel(&self) {
        self.0.store(true, Ordering::Release)
    }
}

pub(super) struct Job<T> {
    pub stop: Stop,
    rx: Receiver<Outcome<T>>,
}
impl<T: Send + 'static> Job<T> {
    pub fn run(work: impl FnOnce(Stop) -> Outcome<T> + Send + 'static) -> Self {
        let stop = Stop::default();
        let flag = stop.clone();
        let (tx, rx) = mpsc::sync_channel(1);
        let _ = std::thread::Builder::new()
            .name("music-library".into())
            .spawn(move || {
                if flag.check().is_err() {
                    return;
                }
                let outcome = work(flag.clone());
                if flag.check().is_ok() {
                    let _ = tx.send(outcome);
                }
            });
        Self { stop, rx }
    }
    pub fn poll(job: &mut Option<Self>) -> Option<Outcome<T>> {
        let value = match job.as_mut()?.rx.try_recv() {
            Ok(v) => v,
            Err(TryRecvError::Empty) => return None,
            Err(TryRecvError::Disconnected) => Err("音乐操作未完成，请重试"),
        };
        *job = None;
        Some(value)
    }
}
impl<T> Drop for Job<T> {
    fn drop(&mut self) {
        self.stop.cancel();
    }
}
#[test]
fn dropped_jobs_signal_cancellation() {
    let task = Job::run(|_| Ok(7));
    let flag = task.stop.clone();
    drop(task);
    assert_eq!(flag.check(), Err(CANCELLED));
}
