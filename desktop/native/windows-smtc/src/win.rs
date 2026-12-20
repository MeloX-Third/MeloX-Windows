use crate::mailbox::{BUTTONS, Mailbox, NEXT, PAUSE, PLAY, PREVIOUS};
use std::{
    cell::RefCell,
    slice,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
};
use windows::{
    Foundation::TypedEventHandler,
    Media::{
        MediaPlaybackStatus, MediaPlaybackType, SystemMediaTransportControls,
        SystemMediaTransportControlsButton, SystemMediaTransportControlsButtonPressedEventArgs,
    },
    Win32::{
        Foundation::{E_FAIL, E_INVALIDARG, HWND, S_OK},
        System::{
            Threading::GetCurrentProcessId,
            WinRT::{
                ISystemMediaTransportControlsInterop, RO_INIT_MULTITHREADED,
                RoGetActivationFactory, RoInitialize, RoUninitialize,
            },
        },
        UI::WindowsAndMessaging::{GA_ROOT, GetAncestor, GetWindowThreadProcessId},
    },
    core::{Error, HSTRING, Result},
};

const MAX_TEXT: u32 = 256;
static CLAIMED: AtomicBool = AtomicBool::new(false);

thread_local! {
    // Session only touched by the JNA owner's dedicated thread. COM callbacks receive a
    // separately owned data-only mailbox, never this Session or any JVM reference.
    static SESSION: RefCell<Option<Session>> = const { RefCell::new(None) };
}

struct Claim;
impl Drop for Claim {
    fn drop(&mut self) {
        CLAIMED.store(false, Ordering::Release);
    }
}

struct Apartment;
impl Drop for Apartment {
    fn drop(&mut self) {
        // Balances exactly one successful RoInitialize (including S_FALSE).
        unsafe { RoUninitialize() };
    }
}

struct Session {
    hwnd: HWND,
    controls: SystemMediaTransportControls,
    token: Option<i64>,
    lease: u64,
    mailbox: Arc<Mutex<Mailbox>>,
    _apartment: Apartment,
    _claim: Claim,
}

impl Session {
    fn new(hwnd: HWND) -> Result<Self> {
        if !owns_window(hwnd) {
            return Err(Error::from_hresult(E_INVALIDARG));
        }
        CLAIMED
            .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
            .map_err(|_| Error::from_hresult(E_FAIL))?;
        let claim = Claim;
        // MTA on the app's one dedicated bridge owner. The WinRT callback has
        // no reference to SWT/AWT/Compose objects and never executes playback.
        unsafe { RoInitialize(RO_INIT_MULTITHREADED)? };
        let apartment = Apartment;
        let name = HSTRING::from("Windows.Media.SystemMediaTransportControls");
        let factory: ISystemMediaTransportControlsInterop = unsafe { RoGetActivationFactory(&name)? };
        let controls: SystemMediaTransportControls = unsafe { factory.GetForWindow(hwnd)? };
        clear(&controls)?;
        Ok(Self {
            hwnd, controls, token: None, lease: 0,
            mailbox: Arc::new(Mutex::new(Mailbox::default())),
            _apartment: apartment, _claim: claim,
        })
    }

    fn unsubscribe(&mut self) -> Result<()> {
        if let Some(token) = self.token {
            self.controls.RemoveButtonPressed(token)?;
            self.token = None;
        }
        Ok(())
    }

    fn subscribe(&mut self) -> Result<u64> {
        let lease = self.lease.checked_add(1).ok_or_else(|| Error::from_hresult(E_FAIL))?;
        self.lease = lease;
        let inbox = self.mailbox.clone();
        let callback = TypedEventHandler::<
            SystemMediaTransportControls,
            SystemMediaTransportControlsButtonPressedEventArgs,
        >::new(move |_, arg| {
            let Ok(arg) = arg.ok() else { return Ok(()); };
            let button = match arg.Button()? {
                SystemMediaTransportControlsButton::Play => PLAY,
                SystemMediaTransportControlsButton::Pause => PAUSE,
                SystemMediaTransportControlsButton::Next => NEXT,
                SystemMediaTransportControlsButton::Previous => PREVIOUS,
                _ => return Ok(()),
            };
            if let Ok(mut queue) = inbox.lock() {
                queue.push(lease, button);
            }
            Ok(())
        });
        self.token = Some(self.controls.ButtonPressed(&callback)?);
        Ok(lease)
    }

    fn disarm(&self) -> Result<()> {
        self.mailbox.lock().map_err(|_| Error::from_hresult(E_FAIL))?.arm(0, 0, 0);
        Ok(())
    }

    fn publish(&mut self, revision: i64, status: i32, buttons: i32, title: &HSTRING, artist: &HSTRING) -> Result<()> {
        if !owns_window(self.hwnd) {
            return Err(Error::from_hresult(E_INVALIDARG));
        }
        self.disarm()?;
        // A delivered callback from a previous subscribed WinRT revision can never
        // be retagged with a replacement track or a replacement capability mask.
        if let Err(error) = self.unsubscribe() {
            let _ = clear(&self.controls);
            return Err(error);
        }
        if status == 0 && revision == 0 && buttons == 0 {
            return clear(&self.controls);
        }
        if revision <= 0 || !matches!(status, 1 | 2) || buttons & !BUTTONS != 0 {
            return Err(Error::from_hresult(E_INVALIDARG));
        }
        // Call WinRT without a mailbox lock. Event publication is armed only after
        // all changes have succeeded for this exact owner and revision.
        let result = (|| {
            let updater = self.controls.DisplayUpdater()?;
            updater.ClearAll()?;
            updater.SetType(MediaPlaybackType::Music)?;
            let props = updater.MusicProperties()?;
            props.SetTitle(title)?;
            props.SetArtist(artist)?;
            updater.Update()?;
            set_buttons(&self.controls, buttons)?;
            self.controls.SetPlaybackStatus(if status == 2 {
                MediaPlaybackStatus::Playing
            } else {
                MediaPlaybackStatus::Paused
            })?;
            let lease = self.subscribe()?;
            self.controls.SetIsEnabled(true)?;
            self.mailbox.lock().map_err(|_| Error::from_hresult(E_FAIL))?.arm(revision, lease, buttons);
            Ok(())
        })();
        if result.is_err() {
            // Fail closed even when a multi-property COM update partially succeeded.
            let _ = clear(&self.controls);
        }
        result
    }

    fn poll(&self) -> Result<Option<(i64, i32)>> {
        if !owns_window(self.hwnd) {
            return Err(Error::from_hresult(E_INVALIDARG));
        }
        Ok(self.mailbox.lock().map_err(|_| Error::from_hresult(E_FAIL))?.pop())
    }
}

impl Drop for Session {
    fn drop(&mut self) {
        // Even if Windows is disposing the peer, make every independent cleanup
        // attempt. A concurrently retired callback is still safe and cannot enqueue.
        let _ = self.disarm();
        let _ = self.unsubscribe();
        let _ = clear(&self.controls);
        // Field drop order preserves COM object lifetime before WinRT apartment release.
    }
}

fn owns_window(hwnd: HWND) -> bool {
    if hwnd.0.is_null() {
        return false;
    }
    let mut pid = 0;
    unsafe {
        GetWindowThreadProcessId(hwnd, Some(&mut pid)) != 0
            && pid == GetCurrentProcessId()
            && GetAncestor(hwnd, GA_ROOT) == hwnd
    }
}

fn set_buttons(value: &SystemMediaTransportControls, buttons: i32) -> Result<()> {
    // Evaluate all independent setter calls even if one operation fails.
    [
        value.SetIsPlayEnabled(buttons & PLAY != 0),
        value.SetIsPauseEnabled(buttons & PAUSE != 0),
        value.SetIsNextEnabled(buttons & NEXT != 0),
        value.SetIsPreviousEnabled(buttons & PREVIOUS != 0),
        value.SetIsStopEnabled(false),
        value.SetIsFastForwardEnabled(false),
        value.SetIsRewindEnabled(false),
        value.SetIsRecordEnabled(false),
        value.SetIsChannelUpEnabled(false),
        value.SetIsChannelDownEnabled(false),
    ].into_iter().collect()
}

fn clear(value: &SystemMediaTransportControls) -> Result<()> {
    [
        value.SetIsEnabled(false),
        set_buttons(value, 0),
        value.SetPlaybackStatus(MediaPlaybackStatus::Closed),
        value.DisplayUpdater().and_then(|updater| {
            let removed = updater.ClearAll();
            let committed = updater.Update();
            removed.and(committed)
        }),
    ].into_iter().collect()
}

fn reply(result: Result<()>) -> i32 {
    result.map_or_else(|err| err.code(), |_| S_OK).0
}

fn with_session<T>(action: impl FnOnce(&mut Session) -> Result<T>) -> Result<T> {
    SESSION.with(|slot| {
        let mut borrowed = slot.try_borrow_mut().map_err(|_| Error::from_hresult(E_FAIL))?;
        action(borrowed.as_mut().ok_or_else(|| Error::from_hresult(E_FAIL))?)
    })
}

unsafe fn text(ptr: *const u16, length: u32) -> Result<HSTRING> {
    if length == 0 {
        return Ok(HSTRING::new());
    }
    if ptr.is_null() || length > MAX_TEXT || !ptr.is_aligned() {
        return Err(Error::from_hresult(E_INVALIDARG));
    }
    // JNA supplies caller-owned UTF-16 data valid only for the synchronous call.
    let units = unsafe { slice::from_raw_parts(ptr, length as usize) };
    if units.contains(&0) {
        return Err(Error::from_hresult(E_INVALIDARG));
    }
    Ok(HSTRING::from_wide(units))
}

#[unsafe(no_mangle)]
pub extern "system" fn MeloXSmtcAbiVersion() -> u32 { 2 }

#[unsafe(no_mangle)]
pub extern "system" fn MeloXSmtcOpen(hwnd: HWND) -> i32 {
    reply(SESSION.with(|slot| {
        let mut slot = slot.try_borrow_mut().map_err(|_| Error::from_hresult(E_FAIL))?;
        if slot.is_some() { return Err(Error::from_hresult(E_FAIL)); }
        *slot = Some(Session::new(hwnd)?);
        Ok(())
    }))
}

/// Each pointer, when its length is nonzero, covers that many UTF-16 units for this call.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn MeloXSmtcPublish(
    revision: i64, status: i32, buttons: i32, title: *const u16, title_len: u32,
    artist: *const u16, artist_len: u32,
) -> i32 {
    reply(with_session(|session| {
        let title = unsafe { text(title, title_len)? };
        let artist = unsafe { text(artist, artist_len)? };
        session.publish(revision, status, buttons, &title, &artist)
    }))
}

/// revision_out must designate one writable, aligned, caller-owned i64.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn MeloXSmtcPoll(revision_out: *mut i64) -> i32 {
    if revision_out.is_null() || !revision_out.is_aligned() { return E_INVALIDARG.0; }
    unsafe { revision_out.write(0) };
    match with_session(|session| session.poll()) {
        Ok(Some((revision, button))) => {
            unsafe { revision_out.write(revision) };
            button
        }
        Ok(None) => 0,
        Err(err) => err.code().0,
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn MeloXSmtcClose() -> i32 {
    reply(SESSION.with(|slot| {
        let session = slot.try_borrow_mut().map_err(|_| Error::from_hresult(E_FAIL))?.take();
        drop(session);
        Ok(())
    }))
}
