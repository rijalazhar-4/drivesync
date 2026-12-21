use crate::protocol::client::ClientError;
use crate::protocol::frame::status;
use windows_sys::Win32::Foundation::{
    NTSTATUS, STATUS_ACCESS_DENIED, STATUS_DEVICE_NOT_CONNECTED, STATUS_DIRECTORY_NOT_EMPTY,
    STATUS_DISK_FULL, STATUS_FILE_IS_A_DIRECTORY, STATUS_INVALID_HANDLE, STATUS_IO_DEVICE_ERROR,
    STATUS_MEDIA_WRITE_PROTECTED, STATUS_NOT_A_DIRECTORY, STATUS_OBJECT_NAME_COLLISION,
    STATUS_OBJECT_NAME_NOT_FOUND, STATUS_SUCCESS,
};

const FILETIME_EPOCH_OFFSET_100NS: u64 = 116_444_736_000_000_000;

pub fn wire_status_to_ntstatus(code: u16) -> NTSTATUS {
    match code {
        status::OK => STATUS_SUCCESS,
        status::NOT_FOUND => STATUS_OBJECT_NAME_NOT_FOUND,
        status::ALREADY_EXISTS => STATUS_OBJECT_NAME_COLLISION,
        status::ACCESS_DENIED => STATUS_ACCESS_DENIED,
        status::NOT_EMPTY => STATUS_DIRECTORY_NOT_EMPTY,
        status::IS_DIRECTORY => STATUS_FILE_IS_A_DIRECTORY,
        status::NOT_DIRECTORY => STATUS_NOT_A_DIRECTORY,
        status::NO_SPACE => STATUS_DISK_FULL,
        status::READ_ONLY => STATUS_MEDIA_WRITE_PROTECTED,
        status::INVALID_HANDLE => STATUS_INVALID_HANDLE,
        _ => STATUS_IO_DEVICE_ERROR,
    }
}

pub fn client_err_to_ntstatus(err: &ClientError) -> NTSTATUS {
    match err {
        ClientError::RemoteStatus(code, _) => wire_status_to_ntstatus(*code),
        ClientError::Disconnected | ClientError::Timeout => STATUS_DEVICE_NOT_CONNECTED,
        ClientError::Protocol(_) => STATUS_IO_DEVICE_ERROR,
    }
}

pub fn unix_ms_to_filetime(ms: i64) -> u64 {
    if ms <= 0 {
        return 0;
    }
    (ms as u64)
        .saturating_mul(10_000)
        .saturating_add(FILETIME_EPOCH_OFFSET_100NS)
}

pub fn filetime_to_unix_ms(ft: u64) -> Option<i64> {
    if ft == 0 || ft == u64::MAX || ft < FILETIME_EPOCH_OFFSET_100NS {
        return None;
    }
    Some(((ft - FILETIME_EPOCH_OFFSET_100NS) / 10_000) as i64)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn maps_all_status_codes_and_filetime() {
        assert_eq!(wire_status_to_ntstatus(status::OK), STATUS_SUCCESS);
        assert_eq!(wire_status_to_ntstatus(status::NOT_FOUND), STATUS_OBJECT_NAME_NOT_FOUND);
        assert_eq!(wire_status_to_ntstatus(status::ALREADY_EXISTS), STATUS_OBJECT_NAME_COLLISION);
        assert_eq!(wire_status_to_ntstatus(status::ACCESS_DENIED), STATUS_ACCESS_DENIED);
        assert_eq!(wire_status_to_ntstatus(status::NOT_EMPTY), STATUS_DIRECTORY_NOT_EMPTY);
        assert_eq!(wire_status_to_ntstatus(status::IS_DIRECTORY), STATUS_FILE_IS_A_DIRECTORY);
        assert_eq!(wire_status_to_ntstatus(status::NOT_DIRECTORY), STATUS_NOT_A_DIRECTORY);
        assert_eq!(wire_status_to_ntstatus(status::NO_SPACE), STATUS_DISK_FULL);
        assert_eq!(wire_status_to_ntstatus(status::READ_ONLY), STATUS_MEDIA_WRITE_PROTECTED);
        assert_eq!(wire_status_to_ntstatus(status::INVALID_HANDLE), STATUS_INVALID_HANDLE);
        assert_eq!(wire_status_to_ntstatus(status::IO_ERROR), STATUS_IO_DEVICE_ERROR);
        assert_eq!(client_err_to_ntstatus(&ClientError::Disconnected), STATUS_DEVICE_NOT_CONNECTED);

        let ms = 1_700_000_000_000i64;
        assert_eq!(filetime_to_unix_ms(unix_ms_to_filetime(ms)), Some(ms));
        assert_eq!(filetime_to_unix_ms(0), None);
        assert_eq!(filetime_to_unix_ms(u64::MAX), None);
    }
}
