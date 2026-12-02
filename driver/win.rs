use crate::{Error, Result, STOPPED};
use std::os::windows::io::{AsRawHandle, RawHandle};
use std::process::Child;
use std::sync::atomic::{AtomicBool, Ordering};
use windows_sys::Win32::Foundation::{CloseHandle, HANDLE, WAIT_ABANDONED, WAIT_OBJECT_0, WAIT_TIMEOUT};
use windows_sys::Win32::System::JobObjects::{
    AssignProcessToJobObject, CreateJobObjectW, JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE,
    JOBOBJECT_EXTENDED_LIMIT_INFORMATION, JobObjectExtendedLimitInformation,
    SetInformationJobObject,
};
use windows_sys::Win32::System::Threading::{CreateMutexW, ReleaseMutex, WaitForSingleObject};

pub struct KillOnCloseJob(HANDLE);

impl KillOnCloseJob {
    pub fn new() -> Result<Self> {
        unsafe {
            let job = CreateJobObjectW(std::ptr::null(), std::ptr::null());
            if job.is_null() {
                return Err(Error::new("Could not create the job object that ties the server to this program."));
            }
            let mut info: JOBOBJECT_EXTENDED_LIMIT_INFORMATION = std::mem::zeroed();
            info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
            let ok = SetInformationJobObject(
                job,
                JobObjectExtendedLimitInformation,
                &info as *const _ as *const _,
                std::mem::size_of::<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>() as u32,
            );
            if ok == 0 {
                CloseHandle(job);
                return Err(Error::new("Could not set up the job object that ties the server to this program."));
            }
            Ok(Self(job))
        }
    }

    pub fn add(&self, child: &Child) -> Result<()> {
        let process: RawHandle = child.as_raw_handle();
        if unsafe { AssignProcessToJobObject(self.0, process as HANDLE) } == 0 {
            return Err(Error::new("Could not put the server in the job object that ties it to this program."));
        }
        Ok(())
    }
}

impl Drop for KillOnCloseJob {
    fn drop(&mut self) {
        unsafe { CloseHandle(self.0) };
    }
}

// A mutex must be released on the thread that took it.
pub struct RunLock(HANDLE);

impl RunLock {
    pub fn acquire(name: &str, stop: Option<&AtomicBool>) -> Result<Self> {
        let wide: Vec<u16> = name.encode_utf16().chain(Some(0)).collect();
        unsafe {
            let handle = CreateMutexW(std::ptr::null(), 0, wide.as_ptr());
            if handle.is_null() {
                return Err(Error::new("Could not create the lock that serialises runs."));
            }
            // A run killed while it held the lock leaves the mutex abandoned; the lock is still ours.
            loop {
                match WaitForSingleObject(handle, 100) {
                    WAIT_OBJECT_0 | WAIT_ABANDONED => return Ok(Self(handle)),
                    WAIT_TIMEOUT => {
                        if stop.is_some_and(|s| s.load(Ordering::Relaxed)) {
                            CloseHandle(handle);
                            return Err(Error::new(STOPPED));
                        }
                    }
                    _ => {
                        CloseHandle(handle);
                        return Err(Error::new("Could not wait for the lock that serialises runs."));
                    }
                }
            }
        }
    }
}

impl Drop for RunLock {
    fn drop(&mut self) {
        unsafe {
            ReleaseMutex(self.0);
            CloseHandle(self.0);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;
    use std::time::{Duration, Instant};

    #[test]
    fn a_run_waiting_for_the_lock_can_be_stopped() {
        let name = format!("world-preview-test-lock-{}", std::process::id());
        let (held, release) = std::sync::mpsc::channel::<()>();
        let (taken, wait_taken) = std::sync::mpsc::channel::<()>();
        let holder = {
            let name = name.clone();
            std::thread::spawn(move || {
                let _lock = RunLock::acquire(&name, None).unwrap();
                taken.send(()).unwrap();
                let _ = release.recv();
            })
        };
        wait_taken.recv().unwrap();
        let stop = Arc::new(AtomicBool::new(false));
        let flag = stop.clone();
        std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(300));
            flag.store(true, Ordering::Relaxed);
        });
        let started = Instant::now();
        let result = RunLock::acquire(&name, Some(&stop));
        assert_eq!(result.err().map(|e| e.to_string()), Some(STOPPED.to_string()));
        assert!(started.elapsed() < Duration::from_secs(5));
        held.send(()).unwrap();
        holder.join().unwrap();
        assert!(RunLock::acquire(&name, None).is_ok());
    }
}
