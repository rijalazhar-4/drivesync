use std::{mem::size_of, net::Ipv4Addr, ptr::null};
use windows_sys::Win32::{
    Foundation::{ERROR_BUFFER_OVERFLOW, NO_ERROR},
    NetworkManagement::{
        IpHelper::{
            GetAdaptersAddresses, GAA_FLAG_INCLUDE_GATEWAYS, IF_TYPE_SOFTWARE_LOOPBACK,
            IF_TYPE_TUNNEL, IP_ADAPTER_ADDRESSES_LH,
        },
        Ndis::IfOperStatusUp,
    },
    Networking::WinSock::{AF_INET, SOCKADDR_IN, SOCKET_ADDRESS},
};

pub(super) struct Interface {
    pub ip: Ipv4Addr,
    pub targets: Vec<Ipv4Addr>,
}

fn ipv4(address: SOCKET_ADDRESS) -> Option<Ipv4Addr> {
    if address.lpSockaddr.is_null() || address.iSockaddrLength < size_of::<SOCKADDR_IN>() as i32 {
        return None;
    }
    let address = unsafe { &*address.lpSockaddr.cast::<SOCKADDR_IN>() };
    (address.sin_family == AF_INET)
        .then(|| Ipv4Addr::from(unsafe { address.sin_addr.S_un.S_addr }.to_ne_bytes()))
}

pub(super) fn ipv4_interfaces() -> Vec<Interface> {
    let mut length = 15_000;
    for _ in 0..3 {
        // The API returns pointers into this buffer. Use aligned storage and walk the
        // lists while it remains allocated.
        let mut buffer = vec![0_u64; (length as usize).div_ceil(size_of::<u64>())];
        let first = buffer.as_mut_ptr().cast::<IP_ADAPTER_ADDRESSES_LH>();
        let result = unsafe {
            GetAdaptersAddresses(
                AF_INET.into(),
                GAA_FLAG_INCLUDE_GATEWAYS,
                null(),
                first,
                &mut length,
            )
        };
        match result {
            ERROR_BUFFER_OVERFLOW if length <= 1_048_576 => continue,
            NO_ERROR => {
                let mut interfaces = Vec::new();
                let mut next = first;
                while let Some(adapter) = unsafe { next.as_ref() } {
                    next = adapter.Next;
                    if adapter.OperStatus != IfOperStatusUp
                        || matches!(adapter.IfType, IF_TYPE_SOFTWARE_LOOPBACK | IF_TYPE_TUNNEL)
                    {
                        continue;
                    }
                    let mut candidates = Vec::new();
                    let mut gateway = adapter.FirstGatewayAddress;
                    while let Some(entry) = unsafe { gateway.as_ref() } {
                        candidates.extend(ipv4(entry.Address));
                        gateway = entry.Next;
                    }
                    candidates.extend(ipv4(adapter.Dhcpv4Server));

                    let mut unicast = adapter.FirstUnicastAddress;
                    while let Some(entry) = unsafe { unicast.as_ref() } {
                        unicast = entry.Next;
                        let Some(ip) = ipv4(entry.Address)
                            .filter(|ip| !ip.is_unspecified() && !ip.is_loopback())
                        else {
                            continue;
                        };
                        let targets = on_link_targets(ip, entry.OnLinkPrefixLength, &candidates);
                        if !targets.is_empty() {
                            interfaces.push(Interface { ip, targets });
                        }
                    }
                }
                return interfaces;
            }
            _ => break,
        }
    }
    Vec::new()
}

fn on_link_targets(ip: Ipv4Addr, prefix: u8, candidates: &[Ipv4Addr]) -> Vec<Ipv4Addr> {
    if !(1..=31).contains(&prefix) {
        return Vec::new();
    }
    let mask = u32::MAX << (32 - prefix);
    let network = u32::from(ip) & mask;
    let mut targets: Vec<_> = candidates
        .iter()
        .copied()
        .filter(|candidate| {
            *candidate != ip
                && !candidate.is_unspecified()
                && !candidate.is_multicast()
                && u32::from(*candidate) & mask == network
        })
        .collect();
    if prefix < 31 {
        targets.push(Ipv4Addr::from(network | !mask));
    }
    targets.sort_unstable();
    targets.dedup();
    targets
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hotspot_targets_use_the_adapter_subnet_and_local_gateway() {
        let ip = Ipv4Addr::new(192, 168, 117, 22);
        let hotspot = Ipv4Addr::new(192, 168, 117, 1);
        let unrelated = Ipv4Addr::new(10, 0, 0, 1);
        let broadcast = Ipv4Addr::new(192, 168, 117, 63);
        assert_eq!(
            on_link_targets(ip, 26, &[hotspot, unrelated, ip, hotspot]),
            [hotspot, broadcast]
        );
        assert!(on_link_targets(ip, 0, &[hotspot]).is_empty());
        assert!(on_link_targets(ip, 32, &[hotspot]).is_empty());
    }
}
