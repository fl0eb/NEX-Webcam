/*
 * direct.c - part of usbg_uvc. Pictures straight from the camera's JPEG packer, firmware 1.03 of the NEX-6 only.
 *
 * Sony's sequence for app pictures asks for a picture, packs it, and only then asks for the next one. The next one
 * then comes one step too late, which halves the rate. And the function an app calls to fetch a finished picture
 * takes 21 ms. Here the next picture is asked for as soon as the present one has gone to the packer, and a finished
 * JPEG is copied to the USB buffers by the packer's own thread (under 1 ms).
 *
 * The sequence is a state machine with one function per state. Five of these functions (pointers in RAM) are
 * replaced, and only if all of them are exactly the known ones. A restart of the camera undoes it.
 */
typedef int (*sfr_fn)(void *state, void *seq);
#define SFR     ((u32 *)0xc3a9416c)              /* the sequence: vtable, state, .., close asked [4], messages [5..7] */
#define SFR_BUF ((u8 *)SFR + 0xf4)               /* 12 output buffers of 12 bytes: use, handle, time, size */
#define SFR_MSG ((u8 *)0xc3a943cc)               /* the message being handled: sender, id, .. */
#define ST_ARMED 0xc3cbaeac
#define ST_WAIT  0xc3cbaeb0                      /* for a picture */
#define ST_SENT  0xc3cbaeb4                      /* to the packer */
#define ST_PACK  0xc3cbaeb8                      /* waits for the packer */
#define MSG_PICTURE 0x9011
#define sfr_state SFR[1]
#define sfr_close SFR[4]

static int sfr_accept(void *, void *), sfr_armed(void *, void *), sfr_wait(void *, void *),
	sfr_pack(void *, void *), sfr_done(void *, void *);
enum { H_ACCEPT, H_ARMED, H_WAIT, H_PACK, H_DONE, N_HOOKS };
static const struct { u32 slot, was; sfr_fn now; } hooks[N_HOOKS] = {
	{ 0xc3a3c638, 0xc39525ad, sfr_accept },  /* a message came: 0 = ignore it */
	{ 0xc3a3c888, 0xc35e9bf1, sfr_armed },   /* asks for a picture */
	{ 0xc3a3c8b8, 0xc35e9c21, sfr_wait },    /* a picture came: to the packer */
	{ 0xc3a3c918, 0xc35e9f17, sfr_pack },    /* the packer is done */
	{ 0xc3a3c8d0, 0xc35ea29b, sfr_done },    /* close, or armed again */
};
#define sony(i) ((sfr_fn)hooks[i].was)
static int hooked;
static int asked, have;                          /* the next picture is asked for / has come already */
static u8 held[256];                             /* its message */
static u32 c_early, c_lost, c_packed, c_kb, c_part;

static void sfr_set(u32 state) { ((void (*)(void *, u32))((u32 *)SFR[0])[8])(SFR, state); }

static int sfr_accept(void *seq, void *msg)
{
	if (*(u16 *)(SFR_MSG + 2) != MSG_PICTURE)
		return 1;
	if (asked && (sfr_state == ST_SENT || sfr_state == ST_PACK)) {
		memcpy(held, SFR_MSG, sizeof(held));
		have = 1;
		asked = 0;
		c_early++;
		return 0;
	}
	asked = 0;
	return 1;
}

static int sfr_armed(void *state, void *seq)
{
	if (have) {
		have = 0;
		memcpy(SFR_MSG, held, sizeof(held));
		SFR[6] = (u32)SFR_MSG;
		sfr_set(ST_WAIT);
		return sfr_wait((void *)ST_WAIT, seq);
	}
	if (asked) {
		sfr_set(ST_WAIT);
		return 0;
	}
	return sony(H_ARMED)(state, seq);
}

static int sfr_wait(void *state, void *seq)
{
	int rc = sony(H_WAIT)(state, seq);

	/* now the picture is with the packer, or it was given up */
	if (sfr_state == ST_SENT && !asked && !have && !sfr_close) {
		asked = 1;
		((int (*)(u32, u32))0xc362f415)(0x01234567, 1);  /* the next one, as soon as possible */
	}
	return rc;
}

static int sfr_done(void *state, void *seq)
{
	if (sfr_close && (have || asked)) {      /* a picture is still on the way: finish it, then close */
		sfr_set(ST_ARMED);
		return sfr_armed((void *)ST_ARMED, seq);
	}
	return sony(H_DONE)(state, seq);
}

static int sfr_pack(void *state, void *seq)
{
	struct uvc_dev *d = the_dev;
	u32 *m = (u32 *)SFR_MSG, len = m[3], map[20];
	u8 *b = SFR_BUF;
	int i;

	for (i = 0; i < 12 && b[0] != 2; i++)    /* 2 = being written */
		b += 12;
	if (!m[2]) {
		c_packed++;
		c_part += len;
		c_kb += c_part >> 10;
		c_part &= 1023;
	}
	if (i < 12 && !m[2] && len > 4 && len <= FRAME_MAX && d && d->started) {
		if (mutex_trylock(&d->io_mutex)) {
			memset(map, 0, sizeof(map));
			map[1] = *(u16 *)(b + 2);
			((int (*)(void *))0xc3791525)(map);
			memcpy(d->spare + UVC_HDR_LEN, (void *)map[3], len);
			((int (*)(void *))0xc37914d3)(map);
			uvc_take(d, len);
			mutex_unlock(&d->io_mutex);
		} else {
			c_lost++;
		}
	}
	return sony(H_PACK)(state, seq);
}

static void direct_on(void)
{
	u32 v;
	int i;

	for (i = 0; i < N_HOOKS; i++)
		if (probe_kernel_read(&v, (void *)hooks[i].slot, 4) || v != hooks[i].was) {
			printk(KERN_INFO DRV ": other firmware, pictures come from the app\n");
			return;
		}
	for (i = 0; i < N_HOOKS; i++)
		*(sfr_fn *)hooks[i].slot = hooks[i].now;
	hooked = 1;
}

/* Only while no app has a sequence open, see setup.sh. */
static void direct_off(void)
{
	int i;

	for (i = 0; hooked && i < N_HOOKS; i++)
		*(u32 *)hooks[i].slot = hooks[i].was;
	hooked = 0;
}
