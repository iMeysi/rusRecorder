use std::ffi::{c_char, c_int, c_void};

pub type JniEnvPtr = *mut c_void;
pub type JObject = *mut c_void;

#[repr(C)]
pub struct AMediaCodec {
    _private: [u8; 0],
}

#[repr(C)]
pub struct AMediaFormat {
    _private: [u8; 0],
}

#[repr(C)]
pub struct AMediaMuxer {
    _private: [u8; 0],
}

#[repr(C)]
pub struct ANativeWindow {
    _private: [u8; 0],
}

#[repr(C)]
#[derive(Default, Clone, Copy)]
pub struct AMediaCodecBufferInfo {
    pub offset: i32,
    pub size: i32,
    pub presentation_time_us: i64,
    pub flags: u32,
}

pub type OnAsyncInputAvailable =
    unsafe extern "C" fn(codec: *mut AMediaCodec, userdata: *mut c_void, index: i32);

pub type OnAsyncOutputAvailable = unsafe extern "C" fn(
    codec: *mut AMediaCodec,
    userdata: *mut c_void,
    index: i32,
    info: *mut AMediaCodecBufferInfo,
);

pub type OnAsyncFormatChanged = unsafe extern "C" fn(
    codec: *mut AMediaCodec,
    userdata: *mut c_void,
    format: *mut AMediaFormat,
);

pub type OnAsyncError = unsafe extern "C" fn(
    codec: *mut AMediaCodec,
    userdata: *mut c_void,
    error: c_int,
    action_code: i32,
    detail: *const c_char,
);

#[repr(C)]
pub struct AMediaCodecOnAsyncNotifyCallback {
    pub on_async_input_available: Option<OnAsyncInputAvailable>,
    pub on_async_output_available: Option<OnAsyncOutputAvailable>,
    pub on_async_format_changed: Option<OnAsyncFormatChanged>,
    pub on_async_error: Option<OnAsyncError>,
}

pub const COLOR_FORMAT_SURFACE: i32 = 0x7F000789;
pub const CONFIGURE_FLAG_ENCODE: u32 = 1;
pub const OUTPUT_FORMAT_MPEG_4: c_int = 0;

pub const BUFFER_FLAG_KEY_FRAME: u32 = 1;
pub const BUFFER_FLAG_CODEC_CONFIG: u32 = 2;
pub const BUFFER_FLAG_END_OF_STREAM: u32 = 4;

pub const PRIO_PROCESS: c_int = 0;

#[link(name = "mediandk")]
extern "C" {
    pub fn AMediaFormat_new() -> *mut AMediaFormat;
    pub fn AMediaFormat_delete(format: *mut AMediaFormat) -> c_int;
    pub fn AMediaFormat_setString(
        format: *mut AMediaFormat,
        name: *const c_char,
        value: *const c_char,
    );
    pub fn AMediaFormat_setInt32(format: *mut AMediaFormat, name: *const c_char, value: i32);
    pub fn AMediaFormat_setInt64(format: *mut AMediaFormat, name: *const c_char, value: i64);
    pub fn AMediaFormat_getBuffer(
        format: *mut AMediaFormat,
        name: *const c_char,
        data: *mut *mut c_void,
        size: *mut usize,
    ) -> bool;
    pub fn AMediaFormat_setBuffer(
        format: *mut AMediaFormat,
        name: *const c_char,
        data: *const c_void,
        size: usize,
    );

    pub fn AMediaCodec_createEncoderByType(mime_type: *const c_char) -> *mut AMediaCodec;
    pub fn AMediaCodec_setAsyncNotifyCallback(
        codec: *mut AMediaCodec,
        callback: AMediaCodecOnAsyncNotifyCallback,
        userdata: *mut c_void,
    ) -> c_int;
    pub fn AMediaCodec_configure(
        codec: *mut AMediaCodec,
        format: *const AMediaFormat,
        surface: *mut ANativeWindow,
        crypto: *mut c_void,
        flags: u32,
    ) -> c_int;
    pub fn AMediaCodec_createInputSurface(
        codec: *mut AMediaCodec,
        surface: *mut *mut ANativeWindow,
    ) -> c_int;
    pub fn AMediaCodec_start(codec: *mut AMediaCodec) -> c_int;
    pub fn AMediaCodec_stop(codec: *mut AMediaCodec) -> c_int;
    pub fn AMediaCodec_delete(codec: *mut AMediaCodec) -> c_int;
    pub fn AMediaCodec_signalEndOfInputStream(codec: *mut AMediaCodec) -> c_int;
    pub fn AMediaCodec_getOutputFormat(codec: *mut AMediaCodec) -> *mut AMediaFormat;
    pub fn AMediaCodec_getOutputBuffer(
        codec: *mut AMediaCodec,
        idx: usize,
        out_size: *mut usize,
    ) -> *mut u8;
    pub fn AMediaCodec_releaseOutputBuffer(
        codec: *mut AMediaCodec,
        idx: usize,
        render: bool,
    ) -> c_int;

    pub fn AMediaMuxer_new(fd: c_int, format: c_int) -> *mut AMediaMuxer;
    pub fn AMediaMuxer_addTrack(
        muxer: *mut AMediaMuxer,
        format: *const AMediaFormat,
    ) -> isize;
    pub fn AMediaMuxer_start(muxer: *mut AMediaMuxer) -> c_int;
    pub fn AMediaMuxer_writeSampleData(
        muxer: *mut AMediaMuxer,
        track_idx: usize,
        data: *const u8,
        info: *const AMediaCodecBufferInfo,
    ) -> c_int;
    pub fn AMediaMuxer_stop(muxer: *mut AMediaMuxer) -> c_int;
    pub fn AMediaMuxer_delete(muxer: *mut AMediaMuxer) -> c_int;
}

#[link(name = "android")]
extern "C" {
    pub fn ANativeWindow_toSurface(env: JniEnvPtr, window: *mut ANativeWindow) -> JObject;
    pub fn ANativeWindow_release(window: *mut ANativeWindow);
}

extern "C" {
    pub fn setpriority(which: c_int, who: u32, prio: c_int) -> c_int;
}
