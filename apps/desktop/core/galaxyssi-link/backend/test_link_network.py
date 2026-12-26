import json
import socket
import unittest
from types import SimpleNamespace
from unittest.mock import patch

from link_network import LinkNetwork, peer_path, system_proxy
from mqtt_broker_pool import BrokerPool


class LinkNetworkTest(unittest.TestCase):
    def test_mqtt_does_not_inherit_paho_proxy_or_disable_tls(self):
        client = BrokerPool._new_client("emqx", 1)
        client.connect_async("broker.invalid", 8883)
        with patch("paho.mqtt.client.Client._get_proxy", side_effect=AssertionError("proxy inherited")), \
                patch.object(socket, "create_connection") as tcp:
            client._create_socket_connection()
            self.assertEqual(("broker.invalid", 8883), tcp.call_args.args[0])
        self.assertTrue(client._ssl)
        self.assertTrue(client._ssl_context.check_hostname)
        self.assertFalse(client._tls_insecure)

    def test_proxy_detection_does_not_return_config_values(self):
        with patch("link_network.urllib.request.getproxies", return_value={"mqtt": "socks://localhost:123"}):
            self.assertIs(True, system_proxy())

    def test_measured_receive_rate_has_a_fixed_window_and_expires(self):
        network = LinkNetwork()
        network.record("tail", 4000, 10.1)
        network.record("tail", 1000, 10.6)
        network.record("emqx", 1500, 11)
        self.assertEqual({"tail": 1000}, network.receive_rates(11))
        self.assertEqual({"tail": 1000, "emqx": 300}, network.receive_rates(15.3))
        self.assertEqual({}, network.receive_rates(17))

    def test_match_only_live_paired_peers_not_home_relay(self):
        phone, other = "100.64.0.2", "100.64.0.3"
        first = dict(TailscaleIPs=[phone], Active=True, Online=True, Relay="home", CurAddr="endpoint")
        second = dict(first, TailscaleIPs=[other], CurAddr="")
        status = {"Peer": {"first": first, "second": second}}
        with patch("link_network.windows_route_alias", return_value="Virtual Adapter") as lookup:
            self.assertEqual(("direct", "Virtual Adapter"), peer_path(status, (phone,)))
            self.assertEqual(("derp", None), peer_path(status, (other,)))
            self.assertEqual(("mixed", None), peer_path(status, (phone, other)))
            lookup.assert_called_once_with("endpoint")
        first["PeerRelay"] = "relay"
        self.assertEqual(("peer_relay", None), peer_path(status, (phone,)))
        first["Active"] = False
        self.assertEqual(("unknown", None), peer_path(status, (phone,)))
        self.assertEqual(("unknown", None), peer_path(status, ("100.64.0.7",)))

    def test_route_reads_are_cached_and_fail_closed_for_new_peer(self):
        network = LinkNetwork()
        entry = dict(Active=True, Online=True, TailscaleIPs=["100.64.0.2"], CurAddr="endpoint")
        with patch("link_network.subprocess.run", return_value=SimpleNamespace(
                stdout=json.dumps({"Peer": {"only": entry}}))) as read:
            for _ in range(2):
                self.assertEqual(("direct", None), network.route(("100.64.0.2",), "tailscale"))
            read.assert_called_once()
            read.side_effect = OSError()
            self.assertEqual(("unknown", None), network.route(("100.64.0.3",), "tailscale"))
