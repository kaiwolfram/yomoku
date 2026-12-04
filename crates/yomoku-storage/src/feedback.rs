use nostr::{
    nips::nip49::{EncryptedSecretKey, KeySecurity},
    prelude::{FromBech32, Keys, ToBech32},
};
use rusqlite::OptionalExtension;

use crate::{Storage, StorageError};

// Keep this stable for existing databases and backups. It prevents storing a
// raw nsec and is public to anyone who can inspect the app.
const PASSWORD: &str = "yomoku-feedback-key-v1";
const LOG_N: u8 = 14;

impl Storage {
    pub fn feedback_signing_keys(&self) -> Result<Keys, StorageError> {
        if let Some(keys) = self.load_feedback_signing_keys()? {
            return Ok(keys);
        }

        let keys = Keys::generate();
        let encrypted =
            EncryptedSecretKey::new(keys.secret_key(), PASSWORD, LOG_N, KeySecurity::Unknown)
                .map_err(|_| StorageError::InvalidFeedbackIdentity)?
                .to_bech32()
                .map_err(|_| StorageError::InvalidFeedbackIdentity)?;
        let inserted = self.connection.execute(
            "INSERT INTO feedback_identity (id, encrypted_nsec) VALUES (1, ?1)
             ON CONFLICT(id) DO NOTHING",
            [encrypted],
        )?;
        if inserted == 1 {
            return Ok(keys);
        }
        self.load_feedback_signing_keys()?
            .ok_or(StorageError::InvalidFeedbackIdentity)
    }

    pub(crate) fn load_feedback_signing_keys(&self) -> Result<Option<Keys>, StorageError> {
        let encrypted: Option<String> = self
            .connection
            .query_row(
                "SELECT encrypted_nsec FROM feedback_identity WHERE id = 1",
                [],
                |row| row.get(0),
            )
            .optional()?;
        encrypted
            .map(|encrypted| {
                EncryptedSecretKey::from_bech32(&encrypted)
                    .and_then(|value| value.decrypt_with_max_log_n(PASSWORD, LOG_N))
                    .map(Keys::new)
                    .map_err(|_| StorageError::InvalidFeedbackIdentity)
            })
            .transpose()
    }
}
