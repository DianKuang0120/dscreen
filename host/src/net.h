/* net.h — TCP control channel + UDP video sender */
#pragma once
#include <stdint.h>

struct net;
struct net_ev { int type; int a, b; };

struct net *net_init(int tcp_port, int udp_port);
void net_set_stream_info(struct net *n, int w, int h, int fps, int codec,
			 const uint8_t *sps, int sps_len,
			 const uint8_t *pps, int pps_len);
int net_has_client(struct net *n);
int net_client_gen(struct net *n);   /* bumps on every new client connection */
int net_pop_event(struct net *n, struct net_ev *ev);
void net_send_frame(struct net *n, const uint8_t *au, int len, int key, uint16_t frame_id);
void net_destroy(struct net *n);
