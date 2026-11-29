//! Manual backups share the storage FIFO without changing the core model.

use std::path::PathBuf;

use crate::{imports::worker_closed, storage::Job, AnalyzerLifecycle};

pub use yomoku_storage::BackupError;

pub enum BackupOperation {
    Snapshot(PathBuf),
    Restore(PathBuf),
}

pub(crate) type BackupCallback = Box<dyn FnOnce(Result<(), BackupError>) + Send>;

impl AnalyzerLifecycle {
    pub fn run_backup(
        &self,
        operation: BackupOperation,
        callback: impl FnOnce(Result<(), BackupError>) + Send + 'static,
    ) -> std::io::Result<()> {
        self.sender
            .upgrade()
            .ok_or_else(worker_closed)?
            .send(Job::Backup(operation, Box::new(callback)))
            .map_err(|_| worker_closed())
    }
}
