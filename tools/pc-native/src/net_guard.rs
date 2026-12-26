use crate::Session;
use std::{net::Ipv4Addr, ptr::null};
use windows_sys::Win32::{
    Foundation::{ERROR_ACCESS_DENIED, ERROR_FILE_NOT_FOUND, ERROR_NOT_FOUND, NO_ERROR},
    NetworkManagement::{
        IpHelper::{
            FreeMibTable, GetBestRoute2, GetIfEntry2, GetIpForwardTable2, GetIpInterfaceEntry,
            SetIpInterfaceEntry, IF_TYPE_ETHERNET_CSMACD, MIB_IF_ROW2, MIB_IPFORWARD_ROW2,
            MIB_IPFORWARD_TABLE2, MIB_IPINTERFACE_ROW,
        },
        Ndis::{IfOperStatusUp, NET_LUID_LH},
    },
    Networking::WinSock::{
        ADDRESS_FAMILY, AF_INET, AF_INET6, AF_UNSPEC, IN_ADDR, IN_ADDR_0, SOCKADDR_IN,
        SOCKADDR_INET,
    },
};

const USB_PROTECTED_METRIC: u32 = 500;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum RouteGuardOutcome {
    Protected,
    AlreadyProtected,
    NotReady,
    NoOtherDefaultRoute,
    AccessDenied,
    Failed(u32),
}

struct MibTableGuard(*mut MIB_IPFORWARD_TABLE2);

impl Drop for MibTableGuard {
    fn drop(&mut self) {
        // SAFETY: constructed only for a non-null table returned by GetIpForwardTable2.
        unsafe { FreeMibTable(self.0.cast()) };
    }
}

fn is_tether_adapter(adapter: &MIB_IF_ROW2) -> bool {
    // An on-link route alone can belong to a real LAN with an overlapping
    // subnet. Check the driver description, never the user-editable alias.
    if adapter.Type != IF_TYPE_ETHERNET_CSMACD || adapter.OperStatus != IfOperStatusUp {
        return false;
    }
    let name = String::from_utf16_lossy(&adapter.Description).to_ascii_lowercase();
    ["usbncm", "usb ncm", "cdc ncm", "remote ndis", "rndis"]
        .iter()
        .any(|driver| name.contains(driver))
}

fn is_default(row: &MIB_IPFORWARD_ROW2, family: ADDRESS_FAMILY) -> bool {
    // SAFETY: si_family is the common leading field of SOCKADDR_INET.
    row.DestinationPrefix.PrefixLength == 0
        && unsafe { row.DestinationPrefix.Prefix.si_family } == family
        && !row.Loopback
        && row.ValidLifetime != 0
}

fn luid_of(row: &MIB_IPFORWARD_ROW2) -> u64 {
    // SAFETY: Value is the u64 representation of the initialized NET_LUID union.
    unsafe { row.InterfaceLuid.Value }
}

fn is_phone_gateway(row: &MIB_IPFORWARD_ROW2, luid: u64, phone_ip: Ipv4Addr) -> bool {
    is_default(row, AF_INET)
        && luid_of(row) == luid
        // SAFETY: read IN_ADDR only from an IPv4 gateway.
        && unsafe { row.NextHop.si_family == AF_INET
            && row.NextHop.Ipv4.sin_addr.S_un.S_addr == u32::from_ne_bytes(phone_ip.octets()) }
}

fn competing_subnet(best: &MIB_IPFORWARD_ROW2, other: &MIB_IPFORWARD_ROW2) -> bool {
    let prefix = &best.DestinationPrefix;
    let candidate = &other.DestinationPrefix;
    luid_of(best) != luid_of(other)
        && other.ValidLifetime != 0
        && prefix.PrefixLength == candidate.PrefixLength
        // SAFETY: read the address only after checking both family tags.
        && unsafe {
            prefix.Prefix.si_family == AF_INET
                && candidate.Prefix.si_family == AF_INET
                && prefix.Prefix.Ipv4.sin_addr.S_un.S_addr == candidate.Prefix.Ipv4.sin_addr.S_un.S_addr
        }
}

fn interface(luid: u64, family: ADDRESS_FAMILY) -> Result<MIB_IPINTERFACE_ROW, u32> {
    let mut row = MIB_IPINTERFACE_ROW {
        Family: family,
        InterfaceLuid: NET_LUID_LH { Value: luid },
        ..Default::default()
    };
    // SAFETY: row provides a family, LUID and writable output storage.
    match unsafe { GetIpInterfaceEntry(&mut row) } {
        NO_ERROR => Ok(row),
        error => Err(error),
    }
}

fn set_metric(row: &mut MIB_IPINTERFACE_ROW) -> Result<(), u32> {
    if row.Family == AF_INET {
        row.SitePrefixLength = 0;
    }
    // SAFETY: a current row from GetIpInterfaceEntry with only the metric
    // fields changed and the required zero IPv4 site prefix.
    match unsafe { SetIpInterfaceEntry(row) } {
        NO_ERROR => Ok(()),
        error => Err(error),
    }
}

// Windows compares route cost + interface cost. An IPv4 alternative says
// nothing about IPv6 connectivity. A stale route on a down adapter is no help.
fn protected_metric(
    routes: &[MIB_IPFORWARD_ROW2],
    usb: u64,
    family: ADDRESS_FAMILY,
    lookup: impl Fn(u64, ADDRESS_FAMILY) -> Option<MIB_IPINTERFACE_ROW>,
) -> Option<u32> {
    let mut usb_default = false;
    let mut best = None;
    for row in routes.iter().filter(|row| is_default(row, family)) {
        let luid = luid_of(row);
        if luid == usb {
            usb_default = true;
        } else if let Some(iface) = lookup(luid, family) {
            if iface.Connected && !iface.DisableDefaultRoutes {
                let cost = row.Metric.saturating_add(iface.Metric);
                best = Some(best.map_or(cost, |old: u32| old.min(cost)));
            }
        }
    }
    if !usb_default {
        return None;
    }
    Some(USB_PROTECTED_METRIC.max(best?.checked_add(1)?))
}

struct SavedMetric {
    luid: u64,
    family: ADDRESS_FAMILY,
    automatic: bool,
    original: u32,
    applied: u32,
}

impl SavedMetric {
    fn restore_into(&self, iface: &mut MIB_IPINTERFACE_ROW) -> bool {
        // Respect a manual change made while the receiver was running.
        if iface.UseAutomaticMetric || iface.Metric != self.applied {
            return false;
        }
        iface.UseAutomaticMetric = self.automatic;
        iface.Metric = self.original;
        true
    }
}

#[derive(Default)]
pub(crate) struct UsbRouteGuard {
    saved: Vec<SavedMetric>,
}

impl UsbRouteGuard {
    pub(crate) fn restore(&mut self) -> Result<(), u32> {
        let mut result = Ok(());
        self.saved.retain(|saved| {
            let restored = interface(saved.luid, saved.family).and_then(|mut row| {
                if saved.restore_into(&mut row) {
                    set_metric(&mut row)?;
                }
                Ok(())
            });
            match restored {
                Ok(()) | Err(ERROR_NOT_FOUND | ERROR_FILE_NOT_FOUND) => false,
                Err(error) => {
                    result = Err(error);
                    true
                }
            }
        });
        result
    }

    fn protect(&mut self, phone_ip: Ipv4Addr) -> RouteGuardOutcome {
        let dest = SOCKADDR_INET {
            Ipv4: SOCKADDR_IN {
                sin_family: AF_INET,
                sin_port: 0,
                sin_addr: IN_ADDR {
                    S_un: IN_ADDR_0 {
                        S_addr: u32::from_ne_bytes(phone_ip.octets()),
                    },
                },
                sin_zero: [0; 8],
            },
        };
        let mut best = MIB_IPFORWARD_ROW2::default();
        let mut src = SOCKADDR_INET::default();
        // SAFETY: valid input and output pointers for this IPv4 query.
        if unsafe { GetBestRoute2(null(), 0, null(), &dest, 0, &mut best, &mut src) } != NO_ERROR
            || best.DestinationPrefix.PrefixLength == 0
            || best.Loopback
            || unsafe { best.NextHop.Ipv4.sin_addr.S_un.S_addr } != 0
        {
            return RouteGuardOutcome::NotReady;
        }
        let mut adapter = MIB_IF_ROW2 {
            InterfaceLuid: best.InterfaceLuid,
            ..Default::default()
        };
        // SAFETY: a valid interface LUID and writable output row.
        if unsafe { GetIfEntry2(&mut adapter) } != NO_ERROR || !is_tether_adapter(&adapter) {
            return RouteGuardOutcome::NotReady;
        }

        let mut ptr = std::ptr::null_mut();
        // SAFETY: valid table output pointer, owned by the guard on success.
        let error = unsafe { GetIpForwardTable2(AF_UNSPEC, &mut ptr) };
        if error != NO_ERROR {
            return RouteGuardOutcome::Failed(error);
        }
        if ptr.is_null() {
            return RouteGuardOutcome::NotReady;
        }
        let _table = MibTableGuard(ptr);
        // SAFETY: the table holds NumEntries rows and outlives the slice.
        let routes = unsafe {
            std::slice::from_raw_parts((*ptr).Table.as_ptr(), (*ptr).NumEntries as usize)
        };
        let usb = luid_of(&best);
        // Increasing the interface metric must not redirect the phone's own
        // endpoint through another adapter advertising the same subnet.
        if routes.iter().any(|row| competing_subnet(&best, row))
            || !routes
                .iter()
                .any(|row| is_phone_gateway(row, usb, phone_ip))
        {
            return RouteGuardOutcome::NotReady;
        }

        // Keep the default routes intact. USB remains usable if Wi-Fi goes
        // away and the more specific on-link route still carries the backup.
        let mut outcome = RouteGuardOutcome::NoOtherDefaultRoute;
        for family in [AF_INET, AF_INET6] {
            let Some(metric) =
                protected_metric(routes, usb, family, |id, af| interface(id, af).ok())
            else {
                continue;
            };
            if outcome != RouteGuardOutcome::Protected {
                outcome = RouteGuardOutcome::AlreadyProtected;
            }
            if self
                .saved
                .iter()
                .any(|s| s.luid == usb && s.family == family)
            {
                continue;
            }
            let mut iface = match interface(usb, family) {
                Ok(row) => row,
                Err(err) => return RouteGuardOutcome::Failed(err),
            };
            if !iface.Connected || iface.DisableDefaultRoutes || iface.Metric >= metric {
                continue;
            }
            let saved = SavedMetric {
                luid: usb,
                family,
                automatic: iface.UseAutomaticMetric,
                original: iface.Metric,
                applied: metric,
            };
            iface.UseAutomaticMetric = false;
            iface.Metric = metric;
            match set_metric(&mut iface) {
                Ok(()) => {
                    self.saved.push(saved);
                    outcome = RouteGuardOutcome::Protected;
                }
                Err(ERROR_ACCESS_DENIED) => return RouteGuardOutcome::AccessDenied,
                Err(err) => return RouteGuardOutcome::Failed(err),
            }
        }
        outcome
    }
}

pub(crate) fn protect_usb_tether_ip(
    ip: Ipv4Addr,
    session: &Session,
    warned_denied: &mut bool,
) -> RouteGuardOutcome {
    // Never make network changes for a manually entered or unverified peer.
    if session.0.auto_device.get().is_none() || ip.is_loopback() {
        return RouteGuardOutcome::NotReady;
    }
    let outcome = {
        let mut guard = session.0.usb_routes.lock().unwrap();
        if session.stopped() {
            return RouteGuardOutcome::NotReady;
        }
        guard.protect(ip)
    };
    match outcome {
        RouteGuardOutcome::Protected => {
            session.status("已临时降低 USB 共享的上网优先级，保留高速直连");
        }
        RouteGuardOutcome::AccessDenied if !*warned_denied => {
            *warned_denied = true;
            session.status("USB 共享可能接管电脑默认网络，建议以管理员身份运行 DataBackup.exe");
        }
        RouteGuardOutcome::Failed(error) if !*warned_denied => {
            *warned_denied = true;
            session.status(format!("USB 共享网络保护未完成，Windows 错误 {error}"));
        }
        _ => {}
    }
    outcome
}

#[cfg(test)]
mod tests {
    use super::*;

    fn default_route(luid: u64, family: ADDRESS_FAMILY) -> MIB_IPFORWARD_ROW2 {
        let mut row = MIB_IPFORWARD_ROW2 {
            InterfaceLuid: NET_LUID_LH { Value: luid },
            Metric: 5,
            ValidLifetime: u32::MAX,
            ..Default::default()
        };
        row.DestinationPrefix.Prefix.si_family = family;
        row
    }

    #[test]
    fn overlapping_subnet_does_not_identify_a_tether() {
        for (description, expected) in [
            ("MediaTek Wi-Fi 7 MT7925", false),
            ("Realtek USB GbE Family Controller", false),
            ("UsbNcm Host Device #2", true),
            ("Remote NDIS based Internet Sharing Device", true),
        ] {
            let mut adapter = MIB_IF_ROW2 {
                Type: IF_TYPE_ETHERNET_CSMACD,
                OperStatus: IfOperStatusUp,
                ..Default::default()
            };
            for (c, unit) in adapter
                .Description
                .iter_mut()
                .zip(description.encode_utf16())
            {
                *c = unit;
            }
            assert_eq!(is_tether_adapter(&adapter), expected);
        }
        let phone = Ipv4Addr::new(192, 168, 42, 1);
        let mut route = default_route(100, AF_INET);
        route.NextHop.Ipv4 = SOCKADDR_IN {
            sin_family: AF_INET,
            sin_addr: IN_ADDR {
                S_un: IN_ADDR_0 {
                    S_addr: u32::from_ne_bytes(phone.octets()),
                },
            },
            ..Default::default()
        };
        assert!(is_phone_gateway(&route, 100, phone));
        assert!(!is_phone_gateway(
            &route,
            100,
            Ipv4Addr::new(192, 168, 42, 2)
        ));
        assert!(!is_phone_gateway(&route, 101, phone));
    }

    #[test]
    fn a_second_route_to_the_same_subnet_makes_metric_changes_unsafe() {
        let mut best = default_route(100, AF_INET);
        best.DestinationPrefix.PrefixLength = 24;
        let mut other = best;
        assert!(!competing_subnet(&best, &other));
        other.InterfaceLuid.Value = 200;
        assert!(competing_subnet(&best, &other));
        other.DestinationPrefix.PrefixLength = 16;
        assert!(!competing_subnet(&best, &other));
    }

    #[test]
    fn requires_a_live_alternative_for_each_address_family() {
        let mut routes = [
            default_route(100, AF_INET),
            default_route(100, AF_INET6),
            default_route(200, AF_INET),
            default_route(300, AF_INET6),
        ];
        let lookup = |id: u64, _| {
            Some(MIB_IPINTERFACE_ROW {
                Connected: id != 300,
                Metric: 520,
                ..Default::default()
            })
        };
        assert_eq!(protected_metric(&routes, 100, AF_INET, lookup), Some(526));
        assert_eq!(protected_metric(&routes, 100, AF_INET6, lookup), None);
        assert_eq!(protected_metric(&routes[..2], 100, AF_INET, lookup), None);
        routes[2].ValidLifetime = 0;
        assert_eq!(protected_metric(&routes, 100, AF_INET, lookup), None);
    }

    #[test]
    fn restores_original_metric_without_overwriting_user_changes() {
        for automatic in [false, true] {
            let saved = SavedMetric {
                luid: 1,
                family: AF_INET,
                automatic,
                original: 35,
                applied: 500,
            };
            let mut row = MIB_IPINTERFACE_ROW {
                Metric: 500,
                ..Default::default()
            };
            assert!(saved.restore_into(&mut row));
            assert_eq!((row.UseAutomaticMetric, row.Metric), (automatic, 35));
            row.Metric = 650;
            assert!(!saved.restore_into(&mut row));
            assert_eq!(row.Metric, 650);
        }
    }

    #[test]
    fn manual_and_cancelled_sessions_do_not_touch_network_settings() {
        let session = Session::default();
        let ip = Ipv4Addr::new(192, 0, 2, 1);
        assert_eq!(
            protect_usb_tether_ip(ip, &session, &mut false),
            RouteGuardOutcome::NotReady
        );
        session.0.auto_device.set(("test".into(), 1234)).unwrap();
        session.stop();
        assert_eq!(
            protect_usb_tether_ip(ip, &session, &mut false),
            RouteGuardOutcome::NotReady
        );
    }
}
