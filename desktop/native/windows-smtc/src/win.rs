use crate::mailbox::{BUTTONS, MAX_TIMELINE_US, Mailbox, NEXT, PAUSE, PLAY, PREVIOUS, SEEK_POSITION};
use std::{
    cell::RefCell,
    slice,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
};
use windows::{
    Foundation::{TimeSpan, TypedEventHandler},
    Media::{
        MediaPlaybackStatus, MediaPlaybackType, PlaybackPositionChangeRequestedEventArgs, SystemMediaTransportControls,
        SystemMediaTransportControlsTimelineProperties,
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
    position_token: Option<i64>,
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
            hwnd, controls, token: None, position_token: None, lease: 0,
            mailbox: Arc::new(Mutex::new(Mailbox::default())),
            _apartment: apartment, _claim: claim,
        })
    }

    fn unsubscribe(&mut self) -> Result<()> {
        let buttons = if let Some(token) = self.token {
            self.controls.RemoveButtonPressed(token).map(|_| { self.token = None; })
        } else { Ok(()) };
        let position = if let Some(token) = self.position_token {
            self.controls.RemovePlaybackPositionChangeRequested(token).map(|_| { self.position_token = None; })
        } else { Ok(()) };
        buttons.and(position)
    }

    fn subscribe(&mut self, seek: bool) -> Result<u64> {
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
        if seek {
            let inbox = self.mailbox.clone();
            let seek = TypedEventHandler::<
                SystemMediaTransportControls,
                PlaybackPositionChangeRequestedEventArgs,
            >::new(move |_, arg| {
                let Ok(arg) = arg.ok() else { return Ok(()); };
                let ticks = arg.RequestedPlaybackPosition()?.Duration;
                if let Ok(mut queue) = inbox.lock() { queue.push_seek(lease, ticks); }
                Ok(())
            });
            self.position_token = Some(self.controls.PlaybackPositionChangeRequested(&seek)?);
        }
        Ok(lease)
    }

    fn disarm(&self) -> Result<()> {
        self.mailbox.lock().map_err(|_| Error::from_hresult(E_FAIL))?.arm(0, 0, 0, 0);
        Ok(())
    }

    fn publish(&mut self, revision: i64, status: i32, buttons: i32, duration_us: i64, position_us: i64, title: &HSTRING, artist: &HSTRING) -> Result<()> {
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
        if status == 0 && revision == 0 && buttons == 0 && duration_us == 0 && position_us == 0 {
            return clear(&self.controls);
        }
        let seek = buttons & SEEK_POSITION != 0;
        if revision <= 0 || !matches!(status, 1 | 2) || buttons & !BUTTONS != 0
            || (seek && !(1..=MAX_TIMELINE_US).contains(&duration_us))
            || (!seek && duration_us != 0) || !(0..=duration_us).contains(&position_us)
        {
            let _ = clear(&self.controls);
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
            set_timeline(&self.controls, duration_us, position_us)?;
            let lease = self.subscribe(seek)?;
            self.controls.SetIsEnabled(true)?;
            self.mailbox.lock().map_err(|_| Error::from_hresult(E_FAIL))?.arm(revision, lease, buttons, duration_us);
            Ok(())
        })();
        if result.is_err() {
            // Fail closed even when a multi-property COM update partially succeeded.
            let _ = clear(&self.controls);
        }
        result
    }

    fn timeline(&self, revision: i64, duration_us: i64, position_us: i64) -> Result<()> {
        if !owns_window(self.hwnd)
            || !self.mailbox.lock().map_err(|_| Error::from_hresult(E_FAIL))?.allows_timeline(revision, duration_us)
            || !(0..=duration_us).contains(&position_us)
        {
            return Err(Error::from_hresult(E_INVALIDARG));
        }
        // WinRT calls run on the owner thread without a mailbox lock.
        set_timeline(&self.controls, duration_us, position_us)
    }

    fn poll(&self) -> Result<Option<(i64, i32, i64)>> {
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

fn set_timeline(value: &SystemMediaTransportControls, duration_us: i64, position_us: i64) -> Result<()> {
    let end = TimeSpan { Duration: duration_us.checked_mul(10).ok_or_else(|| Error::from_hresult(E_INVALIDARG))? };
    let position = TimeSpan { Duration: position_us.checked_mul(10).ok_or_else(|| Error::from_hresult(E_INVALIDARG))? };
    let zero = TimeSpan { Duration: 0 };
    let timeline = SystemMediaTransportControlsTimelineProperties::new()?;
    timeline.SetStartTime(zero)?;
    timeline.SetMinSeekTime(zero)?;
    timeline.SetPosition(position)?;
    timeline.SetMaxSeekTime(end)?;
    timeline.SetEndTime(end)?;
    value.UpdateTimelineProperties(&timeline)
}

fn clear(value: &SystemMediaTransportControls) -> Result<()> {
    [
        value.SetIsEnabled(false),
        set_buttons(value, 0),
        value.SetPlaybackStatus(MediaPlaybackStatus::Closed),
        set_timeline(value, 0, 0),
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
pub extern "system" fn MeloXSmtcAbiVersion() -> u32 { 3 }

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
    revision: i64, status: i32, buttons: i32, duration_us: i64, position_us: i64, title: *const u16, title_len: u32,
    artist: *const u16, artist_len: u32,
) -> i32 {
    reply(with_session(|session| {
        let title = unsafe { text(title, title_len)? };
        let artist = unsafe { text(artist, artist_len)? };
        session.publish(revision, status, buttons, duration_us, position_us, &title, &artist)
    }))
}

#[unsafe(no_mangle)]
pub extern "system" fn MeloXSmtcSetTimeline(revision: i64, duration_us: i64, position_us: i64) -> i32 {
    reply(with_session(|session| session.timeline(revision, duration_us, position_us)))
}

/// Both output pointers must designate distinct, aligned, writable caller-owned i64 values.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn MeloXSmtcPoll(revision_out: *mut i64, position_out: *mut i64) -> i32 {
    if revision_out.is_null() || position_out.is_null() || !revision_out.is_aligned()
        || !position_out.is_aligned() || revision_out == position_out {
        return E_INVALIDARG.0;
    }
    unsafe { revision_out.write(0); position_out.write(0); }
    match with_session(|session| session.poll()) {
        Ok(Some((revision, button, position))) => {
            unsafe { revision_out.write(revision); position_out.write(position); }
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
