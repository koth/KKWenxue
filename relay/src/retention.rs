//! Result files are a cache only while the worker can supply another copy.
use super::*;

// The regular sweep runs every 5 min. Never evict early close to source expiry.
const IDLE: i64 = 300;
const REFETCH_WINDOW: i64 = 900;

pub(super) fn migrate(db: &Connection) -> rusqlite::Result<()> {
    for name in ["cache_served_at INTEGER", "payload_sha256 TEXT"] {
        let column = name.split_whitespace().next().unwrap();
        let present: bool = db.query_row(
            "SELECT EXISTS(SELECT 1 FROM pragma_table_info('tasks') WHERE name=?)",
            [column],
            |r| r.get(0),
        )?;
        if !present {
            db.execute_batch(&format!("ALTER TABLE tasks ADD COLUMN {name}"))?;
        }
    }
    // The relay is a single process. Reader counts must not outlive a restart.
    db.execute_batch(
        "CREATE TEMP TABLE IF NOT EXISTS readers(path TEXT PRIMARY KEY, active INTEGER NOT NULL);
         CREATE INDEX IF NOT EXISTS tasks_expiry ON tasks(result_expires_at)
           WHERE state='completed' AND result_expires_at IS NOT NULL;
         CREATE INDEX IF NOT EXISTS tasks_result_path ON tasks(result_path) WHERE result_path IS NOT NULL;
         CREATE INDEX IF NOT EXISTS tasks_served ON tasks(cache_served_at)
           WHERE cache_served_at IS NOT NULL;",
    )
}

pub(super) struct Reader {
    db: Arc<Mutex<Connection>>,
    pub path: String,
    sent: u64,
    finished: bool,
}
impl Reader {
    // Pin before opening the file, under the same lock used by the sweeper.
    pub fn begin(db: &Connection, state: &AppState, path: String) -> rusqlite::Result<Self> {
        db.execute(
            "INSERT INTO readers VALUES(?,1) ON CONFLICT(path) DO UPDATE SET active=active+1",
            [&path],
        )?;
        Ok(Self {
            db: state.db.clone(),
            path,
            sent: 0,
            finished: false,
        })
    }

    pub fn record(&mut self, bytes: u64, length: u64, through_end: bool) {
        self.sent += bytes;
        self.finished = through_end && self.sent == length;
    }

    fn release(&self, db: &Connection) -> rusqlite::Result<()> {
        db.execute(
            "UPDATE readers SET active=active-1 WHERE path=?",
            [&self.path],
        )?;
        db.execute(
            "DELETE FROM readers WHERE path=? AND active=0",
            [&self.path],
        )?;
        // A truncated response or a partial range disarms early eviction.
        db.execute("UPDATE tasks SET cache_served_at=? WHERE result_path=? AND result_direct_json IS NOT NULL",
                   params![self.finished.then(now), self.path])?;
        Ok(())
    }
}
impl Drop for Reader {
    fn drop(&mut self) {
        if let Ok(db) = self.db.lock() {
            if let Err(e) = self.release(&db) {
                eprintln!("release result reader: {e}");
            }
        }
    }
}

fn candidates(db: &Connection, current: i64) -> rusqlite::Result<Vec<String>> {
    let mut q = db.prepare(
        "SELECT id FROM tasks WHERE state='completed' AND result_expires_at<=?
         UNION SELECT id FROM tasks WHERE cache_served_at<=?",
    )?;
    let rows = q.query_map(params![current, current - IDLE], |row| row.get(0))?;
    rows.collect()
}

// Retain task history and the chapter identifiers used by existing clients.
// Failed tasks still need their original request for a manual retry.
fn compact_tts(db: &Connection, id: &str) -> rusqlite::Result<()> {
    let Some(raw) = db
        .query_row(
            "SELECT payload_json FROM tasks WHERE id=? AND kind='tts' AND payload_sha256 IS NULL",
            [id],
            |r| r.get::<_, String>(0),
        )
        .optional()?
    else {
        return Ok(());
    };
    let Ok(mut payload) = serde_json::from_str::<Value>(&raw) else {
        return Ok(());
    };
    let mut changed = false;
    for path in ["/request/inline_chapters", "/inline_chapters"] {
        if let Some(chapters) = payload.pointer_mut(path).and_then(Value::as_array_mut) {
            for chapter in chapters.iter_mut().filter_map(Value::as_object_mut) {
                changed |= chapter.remove("canonical_text").is_some();
                changed |= chapter.remove("segments").is_some();
            }
        }
    }
    if changed {
        db.execute(
            "UPDATE tasks SET payload_json=?,payload_sha256=? WHERE id=?",
            params![
                payload.to_string(),
                hex::encode(Sha256::digest(raw.as_bytes())),
                id
            ],
        )?;
    }
    Ok(())
}

fn reap(db: &Connection, root: &std::path::Path, id: &str, current: i64) -> rusqlite::Result<()> {
    // Re-check the current generation, leases and readers after taking the lock.
    let Some((path, expires, direct, served)) = db
        .query_row(
            "SELECT result_path,result_expires_at,result_direct_json,cache_served_at FROM tasks
         WHERE id=? AND state='completed' AND result_expires_at IS NOT NULL
         AND coalesce(lease_until,0)<=? AND coalesce(transfer_lease_until,0)<=?
         AND NOT EXISTS (SELECT 1 FROM readers WHERE path=tasks.result_path)",
            params![id, current, current],
            |r| {
                Ok((
                    r.get::<_, Option<String>>(0)?,
                    r.get::<_, i64>(1)?,
                    r.get::<_, Option<String>>(2)?,
                    r.get::<_, Option<i64>>(3)?,
                ))
            },
        )
        .optional()?
    else {
        return Ok(());
    };
    let source = direct
        .and_then(|s| serde_json::from_str::<DirectResult>(&s).ok())
        .map(|d| d.expires_at)
        .filter(|&t| t > current);
    if expires > current
        && !(path.is_some()
            && served.is_some_and(|t| t <= current - IDLE)
            && source.is_some_and(|t| t >= current + REFETCH_WINDOW))
    {
        return Ok(());
    }
    let tx = db.unchecked_transaction()?;
    if let Some(until) = source {
        tx.execute(
            "UPDATE tasks SET result_path=NULL,cache_served_at=NULL,result_expires_at=?,
            transfer_state='none',transfer_attempts=0,transfer_lease_token=NULL,
            transfer_lease_until=NULL,transfer_error=NULL WHERE id=?",
            params![until, id],
        )?;
    } else {
        compact_tts(&tx, id)?;
        tx.execute(
            "UPDATE tasks SET result_path=NULL,cache_served_at=NULL,result_filename=NULL,
            result_bytes=NULL,result_content_type=NULL,result_sha256=NULL,result_expires_at=NULL,
            result_direct_json=NULL,result_worker_id=NULL,transfer_state='none',transfer_attempts=0,
            transfer_lease_token=NULL,transfer_lease_until=NULL,transfer_error=NULL WHERE id=?",
            [id],
        )?;
    }
    if let Some(path) = path {
        let dir = root.join(id);
        let file = std::path::Path::new(&path);
        if Uuid::parse_str(id).is_err()
            || file.parent() != Some(dir.as_path())
            || file.extension().is_none_or(|ext| ext != "result")
            || dir.is_symlink()
        {
            eprintln!("cleanup: unexpected result path, skipping");
            return Ok(()); // roll back
        }
        if let Err(e) = std::fs::remove_file(file) {
            if e.kind() != std::io::ErrorKind::NotFound {
                eprintln!("cleanup file: {e}");
                return Ok(()); // keep the reference for the next sweep
            }
        }
        let _ = std::fs::remove_dir(dir);
    }
    tx.commit()
}

pub(super) async fn sweep(state: &AppState) {
    let current = now();
    let ids = match candidates(&state.db.lock().unwrap(), current) {
        Ok(ids) => ids,
        Err(e) => {
            eprintln!("cleanup query: {e}");
            return;
        }
    };
    for id in ids {
        if let Err(e) = reap(&state.db.lock().unwrap(), &state.temp_dir, &id, current) {
            eprintln!("cleanup task: {e}");
        }
        tokio::task::yield_now().await;
    }
}
