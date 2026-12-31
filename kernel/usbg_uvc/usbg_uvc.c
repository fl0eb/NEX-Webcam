/*
 * usbg_uvc - USB webcam (UVC, MJPEG and H.264) for the USB gadget core of the Sony NEX-6
 * (CXD4132, kernel 2.6.29.6-rt24-alp_nl).
 *
 * Registers two function drivers with usb_gadgetcore, for the control and the streaming interface, and starts the
 * core with its own descriptors when the app asks for it. Pictures go out on one bulk endpoint, one USB transfer for
 * each picture. They come from the app (one write() to /uvcdev for each), from the JPEG packer (direct.c) or from
 * the movie encoder (h264.c). The computer's camera settings are kept here, the app reads and applies them.
 *
 * RAM only: nothing is written to flash, a restart of the camera removes it.
 */
#include <linux/module.h>
#include <linux/kernel.h>
#include <linux/init.h>
#include <linux/slab.h>
#include <linux/fs.h>
#include <linux/cdev.h>
#include <linux/device.h>
#include <linux/uaccess.h>
#include <linux/mutex.h>
#include <linux/spinlock.h>
#include <linux/delay.h>
#include <linux/kthread.h>
#include <linux/sched.h>
#include <linux/wait.h>
#include <linux/io.h>
#ifdef TEST_ACCESS
#include <linux/kmod.h>
#include <linux/vmalloc.h>
#include <linux/workqueue.h>
#endif
#include <linux/usb/ch9.h>
#include <linux/usb/gadget.h>
#include <linux/usb/gcore/usb_event.h>
#include <linux/usb/gcore/usb_gadgetcore.h>
#include <linux/usb/gcore/usb_otgcore.h>

#define DRV "usbg_uvc"
#define UVC_CONFIG_NUM    1
#define UVC_VS_INTERFACE  1

/* UVC class-specific request codes */
#define UVC_SET_CUR 0x01
#define UVC_GET_CUR 0x81
#define UVC_GET_MIN 0x82
#define UVC_GET_MAX 0x83
#define UVC_GET_RES 0x84
#define UVC_GET_LEN 0x85
#define UVC_GET_INFO 0x86
#define UVC_GET_DEF 0x87

/* VS interface control selectors (wValue high byte) */
#define UVC_VS_PROBE_CONTROL  0x01
#define UVC_VS_COMMIT_CONTROL 0x02

/* uvc_streaming_control (UVC 1.0: the first 26 bytes, UVC 1.1: 34) */
struct uvc_streaming_control {
	__le16 bmHint;
	__u8   bFormatIndex;
	__u8   bFrameIndex;
	__le32 dwFrameInterval;
	__le16 wKeyFrameRate;
	__le16 wPFrameRate;
	__le16 wCompQuality;
	__le16 wCompWindowSize;
	__le16 wDelay;
	__le32 dwMaxVideoFrameSize;
	__le32 dwMaxPayloadTransferSize;
	__le32 dwClockFrequency;
	__u8   bmFramingInfo, bPreferedVersion, bMinVersion, bMaxVersion;
} __attribute__((packed));

#define EP0_BUFSZ 64
#ifdef TEST_ACCESS
#define UVC_TEST 1
#else
#define UVC_TEST 0
#endif

/* Camera settings a host can change with its standard webcam dialog. They are
 * only kept here: the app reads them from the status line and applies them. */
struct uvc_ctl {
	const char *name;
	u8 unit, cs, len;        /* camera terminal or processing unit, selector, value size */
	u8 at;                   /* place in the value, for selectors with two settings */
	u16 scale;               /* the computer sees the setting times this */
	s16 min, max, res, def;
	s32 cur;
};
#define UVC_CT_ID 1
/* exposure mode, exposure time, focus, iris, zoom, pan/tilt, focus auto */
#define UVC_CT_CONTROLS 0x20AAA
#define UVC_PU_ID 3
/* brightness contrast hue saturation sharpness gamma wb backlight gain wb-auto */
#define UVC_PU_CONTROLS 0x137F
#define P(cs, len) UVC_PU_ID, cs, len, 0, 1
#define C(cs, len) UVC_CT_ID, cs, len, 0, 1
static struct uvc_ctl ctls[] = {
	{ "ev",   P(0x02, 2), -9, 9, 1, 0, 0 },  /* brightness = exposure compensation, 1/3 stops */
	{ "con",  P(0x03, 2), 0, 6, 1, 3, 3 },   /* contrast, 3 = the camera's 0 */
	{ "iso",  P(0x04, 2), 0, 9, 1, 0, 0 },   /* gain: 0 = automatic, 1 = ISO 100 ... 9 = ISO 25600 */
	{ "sat",  P(0x07, 2), 0, 6, 1, 3, 3 },
	{ "shp",  P(0x08, 2), 0, 6, 1, 3, 3 },
	{ "wb",   P(0x0A, 2), 2500, 9900, 100, 5500, 5500 }, /* white balance in kelvin */
	{ "awb",  P(0x0B, 1), 0, 1, 1, 1, 1 },
	/* backlight compensation: highest ISO the automatic may use, 0 = no limit, else as for gain */
	{ "lim",  P(0x01, 2), 0, 9, 1, 0, 0 },
	{ "sty",  P(0x06, 2), 0, 5, 1, 0, 0 },   /* hue = creative style */
	{ "eff",  P(0x09, 2), 0, 8, 1, 0, 0 },   /* gamma = picture effect */
	/* 1 = both by hand, 2 = automatic, 4 = shutter by hand, 8 = aperture by hand; res lists them */
	{ "ae",   C(0x02, 1), 1, 8, 0x0F, 2, 2 },
	{ "exp",  C(0x04, 4), 3, 400, 1, 200, 200 }, /* shutter, 1/10000 s: 1/3200 to 1/25 */
	{ "iris", C(0x09, 2), 100, 2200, 1, 560, 560 }, /* f-number x100 */
	{ "af",   C(0x08, 1), 0, 1, 1, 1, 1 },   /* 1 = focus follows by itself, 0 = stays */
	{ "foc",  C(0x06, 2), 0, 100, 1, 50, 50 }, /* every change focuses once */
	{ "zoom", C(0x0B, 2), 100, 400, 10, 100, 100 }, /* x100 */
	/* pan = focus area, tilt = face detection; the unit is 1/3600 degree, dialogs show degrees */
	{ "area", UVC_CT_ID, 0x0D, 8, 0, 3600, 0, 1, 1, 0, 0 },
	{ "face", UVC_CT_ID, 0x0D, 8, 4, 3600, 0, 1, 1, 0, 0 },
};
#define N_CTLS ((int)ARRAY_SIZE(ctls))

struct uvc_dev {
	struct usb_gadget_func_driver fdrv;
	struct usb_gadget_func_driver vcdrv;  /* control interface */
	struct uvc_ctl *setting;              /* SET_CUR data stage in progress */
	u8 vc_error;
	volatile u32 ctl_seq;                 /* counts changes by the host */
	struct usb_ep *in_ep;      /* bulk IN, from start() */
	struct usb_ep *ep0;        /* control, from class() */
	struct usb_request *ep0req;
	int started;
	spinlock_t lock;

	/* negotiated streaming params */
	struct uvc_streaming_control probe;
	struct uvc_streaming_control commit;

	/* char device for frame input */
	dev_t devno;
	struct cdev cdev;
	struct mutex io_mutex;
	int registered;

	/* current frame being streamed */
	u8 *frame;
	u32 frame_len;
	u32 frame_sent;
	int frame_end;             /* the last piece of a picture: only H.264 pictures can have more than one */
	u8  fid;                   /* toggles each frame (UVC header bit0) */
	struct usb_request *in_req;
	int in_flight;           /* a bulk IN request is queued, not yet complete */
	int committing;          /* SET_CUR in progress is a COMMIT */
	int host_streaming;      /* host has COMMITted; ok to put frames on the wire */
	u8 *pending;             /* next frame, staged while one is in flight */
	u32 pending_len;
	int pending_end;
	u8 *spare;               /* being filled by write(), owned by io_mutex */
	u8 *bufs[3];             /* fixed storage behind frame/pending/spare */
	u32 c_drop;              /* staged frames replaced before being sent */

	/* host-readable diagnostics (no shell available during takeover) */
	volatile u32 c_start, c_write, c_queue, c_complete, c_commit;
	volatile s32 last_qrc, last_cstat;
	volatile u32 c_flush, c_halt;
	volatile u32 c_size;     /* pictures of another size, dropped */
};

static struct uvc_dev *the_dev;

/* Cooperative start: address of the static usb_gadgetcore_ioctl(), taken from
 * /proc/kallsyms by the loader. 0 disables the cooperative ioctls. */
static unsigned long gc_ioctl;
module_param(gc_ioctl, ulong, 0444);
static unsigned long otg_ioctl;          /* same for usb_otgcore_ioctl() */
module_param(otg_ioctl, ulong, 0444);
static int hz = 50;                      /* the camera's PAL/NTSC setting: 50 or 60 */
module_param(hz, int, 0444);
/* Picture sizes offered to the computer, the first is the default. At 50 Hz the
 * camera makes 25 or 50 pictures per second; packing 1080 lines takes too long for
 * 50. At 60 Hz it makes 30 (720 lines at 60 would be uneven: 45). */
static const struct { u16 w, h; } sizes[] = { { 1920, 1080 }, { 1280, 720 } };
#define N_RATES 2
static int rates[2][N_RATES] = { { 25 }, { 25 } };  /* highest first, 0 = none */
#define N_SIZES ((int)ARRAY_SIZE(sizes))
/* A whole picture goes out as one bulk transfer, header included, straight from
 * the buffer write() filled. The camera's JPEGs never exceed 258048 bytes. */
#define UVC_HDR_LEN 2
#define BUF_ORDER 6
#define BUF_SIZE (PAGE_SIZE << BUF_ORDER)
#define FRAME_MAX (BUF_SIZE - UVC_HDR_LEN)

/* 1: offer H.264 from the movie encoder as format 1 and MJPEG as format 2. 0: only MJPEG, as format 1. */
static int h264;
#define CONTROL_LEN (h264 ? 34 : 26)
static DECLARE_WAIT_QUEUE_HEAD(h_wait);  /* the thread that sends H.264 */
static int h_kick, h_again;

static int uvc_is_h264(const struct uvc_streaming_control *c)
{
	return h264 && c->bFormatIndex == 1;
}

/* The offered rate nearest to an interval in 100 ns, 0 = the default */
static int uvc_rate(int frame, u32 interval)
{
	const int *r = rates[frame - 1];

	return r[1] && interval > 10000000 / r[0] * 5 / 4 ? r[1] : r[0];
}

/* streaming control for one of the offered formats, sizes and rates */
static void uvc_fill_streaming_control(struct uvc_streaming_control *c, int format, int frame, u32 interval)
{
	if (format < 1 || format > 1 + h264)
		format = 1;
	memset(c, 0, sizeof(*c));
	c->bmHint = cpu_to_le16(1);
	c->bFormatIndex = format;
	if (frame < 1 || frame > N_SIZES || uvc_is_h264(c))
		frame = 1;
	c->bFrameIndex = frame;
	c->dwFrameInterval = cpu_to_le32(10000000 / (uvc_is_h264(c) ? hz : uvc_rate(frame, interval)));
	c->dwMaxVideoFrameSize = cpu_to_le32(sizes[frame - 1].w * sizes[frame - 1].h * 2);
	c->dwMaxPayloadTransferSize = cpu_to_le32(BUF_SIZE);
	c->dwClockFrequency = cpu_to_le32(384000000);
	c->bmFramingInfo = 3;
}

/* ---- bulk IN streaming ---- */

static void uvc_in_complete(struct usb_ep *ep, struct usb_request *req);

/* queue the current frame as one bulk payload. caller
 * holds d->lock and has ensured in_ep, a frame, and !in_flight. */
static void uvc_queue_next(struct uvc_dev *d)
{
	struct usb_request *req = d->in_req;
	u32 total;
	unsigned mp;
	u8 *b = d->frame;

	if (!d->in_ep || !req || d->frame_len == 0 || d->frame_sent >= d->frame_len)
		return;

	b[0] = UVC_HDR_LEN;                      /* bHeaderLength */
	b[1] = (1 << 7) | (d->frame_end << 1) | (d->fid & 1); /* EOH + EOF + FID */
	d->frame_sent = d->frame_len;
	total = UVC_HDR_LEN + d->frame_len;
	/* a payload must end with a short packet; force a ZLP when the
	 * length is an exact multiple of the endpoint max packet size. */
	mp = d->in_ep->maxpacket ? d->in_ep->maxpacket : 512;
	req->zero = ((total % mp) == 0) ? 1 : 0;

	req->buf = b;
	req->dma = 0;                            /* map this buffer, not the last one */
	req->length = total;
	req->complete = uvc_in_complete;
	req->context = d;
	d->in_flight = 1;
	d->last_qrc = usb_ep_queue(d->in_ep, req, GFP_ATOMIC);
	d->c_queue++;
	if (d->last_qrc)
		d->in_flight = 0;                /* queue failed: not in flight */
}

/* start transmitting a frame if conditions allow. caller holds d->lock. */
static void uvc_kick(struct uvc_dev *d)
{
	if (!d->in_flight && d->in_ep && d->host_streaming &&
	    d->frame_len > 0 && d->frame_sent < d->frame_len)
		uvc_queue_next(d);
}

static void uvc_in_complete(struct usb_ep *ep, struct usb_request *req)
{
	struct uvc_dev *d = req->context;
	unsigned long flags;

	spin_lock_irqsave(&d->lock, flags);
	d->c_complete++;
	d->last_cstat = req->status;
	d->in_flight = 0;

	if (req->status) {
		spin_unlock_irqrestore(&d->lock, flags);
		return;
	}

	/* frame complete: flip FID, then start the next frame if the
	 * userspace feeder has staged one, else go idle. */
	d->fid ^= d->frame_end;
	d->frame_len = 0;
	d->frame_sent = 0;
	if (d->pending_len) {
		u8 *t = d->frame;
		d->frame = d->pending;
		d->frame_len = d->pending_len;
		d->frame_end = d->pending_end;
		d->pending = t;
		d->pending_len = 0;
		uvc_queue_next(d);
	}
	spin_unlock_irqrestore(&d->lock, flags);
	h_kick = 1;
	wake_up(&h_wait);
}

/* Take back a queued transfer and forget the frame it belonged to. Must be
 * called WITHOUT d->lock: the core completes the request from inside
 * usb_ep_dequeue(), and uvc_in_complete() takes the lock. */
static void uvc_flush(struct uvc_dev *d)
{
	struct usb_ep *ep;
	struct usb_request *req = NULL;
	unsigned long flags;

	spin_lock_irqsave(&d->lock, flags);
	ep = d->in_ep;
	if (d->in_flight)
		req = d->in_req;
	if (d->frame_sent)
		d->fid ^= 1;             /* host drops the half-sent frame */
	d->frame_len = 0;
	d->frame_sent = 0;
	spin_unlock_irqrestore(&d->lock, flags);
	if (ep && req) {
		int rc = usb_ep_dequeue(ep, req);

		d->c_flush++;
		if (rc)
			printk(KERN_INFO DRV ": dequeue rc=%d\n", rc);
	}
}

/* ---- char device: userspace writes one JPEG frame per write() ---- */

#ifdef TEST_ACCESS
static ssize_t t_write(const char __user *buf, size_t len);
#endif

/* 1 if the JPEG has the size the computer asked for. After a change of size the
 * camera needs a moment, pictures of the old size must not reach the computer. */
static int uvc_right_size(struct uvc_dev *d, const u8 *b, size_t len)
{
	int i = d->commit.bFrameIndex - 1;
	size_t p = 2;

	while (p + 9 < len && p < 4096 && b[p] == 0xFF) {
		if (b[p + 1] == 0xC0 || b[p + 1] == 0xC1) {
			int h = b[p + 5] << 8 | b[p + 6], w = b[p + 7] << 8 | b[p + 8];

			/* 1080 lines may be coded as 1088 */
			return w == sizes[i].w && h >= sizes[i].h && h < sizes[i].h + 16;
		}
		p += 2 + (b[p + 2] << 8 | b[p + 3]);
	}
	return 0;
}

static int uvc_coop_start(struct uvc_dev *d);
static int uvc_coop_stop(struct uvc_dev *d);
static int uvc_port_idle(struct uvc_dev *d);
static int uvc_offer(struct uvc_dev *d, int with_h264);

/* A write is one JPEG, or a 4-byte command: "UVC+" start, "UVC-" stop,
 * "UVC?" fails with EBUSY unless the port is idle. While stopped: "UVCH" offers H.264 and MJPEG,
 * "UVCJ" only MJPEG. "UVCp" prepares the encoder's parameters, "UVCr" and "UVCs" start and stop
 * sending its pictures. "UVC=ev 1 iso 3" tells the
 * driver what was set on the camera, so the computer reads the right values. */
static void uvc_from_camera(char *s)
{
	char *name;
	int i;

	while ((name = strsep(&s, " ")) && s) {
		char *v = strsep(&s, " ");

		for (i = 0; i < N_CTLS; i++)
			if (!strcmp(ctls[i].name, name)) {
				int n = simple_strtol(v, NULL, 10);

				ctls[i].cur = n < ctls[i].min ? ctls[i].min : n > ctls[i].max ? ctls[i].max : n;
			}
	}
}

/* Sends len bytes in the spare buffer next. end: the picture ends there. Caller holds io_mutex. */
static void uvc_stage(struct uvc_dev *d, size_t len, int end)
{
	unsigned long flags;
	u8 *t;

	spin_lock_irqsave(&d->lock, flags);
	d->c_write++;
	if (d->in_flight) {
		/* never touch the buffer being sent: stage as the next frame */
		if (d->pending_len)
			d->c_drop++;
		t = d->pending;
		d->pending = d->spare;
		d->pending_len = len;
		d->pending_end = end;
	} else {
		t = d->frame;
		d->frame = d->spare;
		d->frame_len = len;
		d->frame_end = end;
		d->frame_sent = 0;
		uvc_kick(d);
	}
	d->spare = t;
	spin_unlock_irqrestore(&d->lock, flags);
}

/* Sends the JPEG of len bytes in the spare buffer as the next picture. Caller holds io_mutex. */
static void uvc_take(struct uvc_dev *d, size_t len)
{
	u8 *in = d->spare + UVC_HDR_LEN;
	size_t n;

	if (uvc_is_h264(&d->commit) || in[0] != 0xFF || in[1] != 0xD8)
		return;
	if (!uvc_right_size(d, in, len)) {
		d->c_size++;
		return;
	}
	/* the camera pads pictures with stray bytes after the end mark */
	for (n = len; n > 4 && n + 512 > len; n--)
		if (in[n - 2] == 0xFF && in[n - 1] == 0xD9) {
			len = n;
			break;
		}
	uvc_stage(d, len, 1);
}

#include "direct.c"
#include "h264.c"

static ssize_t uvc_write(struct file *f, const char __user *buf, size_t len, loff_t *ppos)
{
	struct uvc_dev *d = the_dev;
	ssize_t rc = len;
	u8 *in;

#ifdef TEST_ACCESS
	if (iminor(f->f_path.dentry->d_inode) == 1)
		return t_write(buf, len);
#endif
	if (len < 4 || len > FRAME_MAX)
		return -EINVAL;
	mutex_lock(&d->io_mutex);
	in = d->spare + UVC_HDR_LEN;
	if (copy_from_user(in, buf, len)) {
		rc = -EFAULT;
		goto out;
	}
	if (len == 4 && !memcmp(in, "UVC", 3)) {
		int r = -EINVAL;
		if (in[3] == '+')
			r = uvc_coop_start(d);
		else if (in[3] == '-')
			r = uvc_coop_stop(d);
		else if (in[3] == '?') {
			r = uvc_port_idle(d);
			r = r == 1 ? 0 : (r == 0 ? -EBUSY : r);
		}
		else if (in[3] == 'H' || in[3] == 'J')
			r = uvc_offer(d, in[3] == 'H');
		else if (in[3] == 'p' && h_ctl) {
			h_prepare();
			r = 0;
		} else if (in[3] == 'r' || in[3] == 's') {
			h_on = in[3] == 'r';
			h_kick = 1;
			wake_up(&h_wait);
			r = 0;
		}
		if (r)
			rc = r;
		goto out;
	}
	if (len > 4 && len < 512 && !memcmp(in, "UVC=", 4)) {
		in[len] = 0;
		uvc_from_camera((char *)in + 4);
		goto out;
	}
	if (in[0] != 0xFF || in[1] != 0xD8)
		rc = -EINVAL;
	else if (!hooked)
		uvc_take(d, len);
out:
	mutex_unlock(&d->io_mutex);
	return rc;
}

/* one line of state, then EOF; seek to 0 to read again */
static ssize_t uvc_read(struct file *f, char __user *buf, size_t len, loff_t *ppos)
{
	struct uvc_dev *d = the_dev;
	static char s[900];              /* the app is the only reader */
	int i;
	int n;
	if (*ppos)
		return 0;
	n = snprintf(s, sizeof(s),
		"reg=%d started=%d streaming=%d start=%u write=%u drop=%u queue=%u done=%u commit=%u qrc=%d cstat=%d flush=%u halt=%u size=%u direct=%d early=%u lost=%u packed=%u kb=%u bad=%u\n",
		d->registered, d->started, d->host_streaming, d->c_start, d->c_write,
		d->c_drop, d->c_queue, d->c_complete, d->c_commit, d->last_qrc, d->last_cstat, d->c_flush, d->c_halt, d->c_size, hooked, c_early, c_lost, c_packed, c_kb, c_bad);
	for (i = 0; i < N_CTLS; i++)
		n += scnprintf(s + n, sizeof(s) - n, "%s%s=%d", i ? " " : "", ctls[i].name, ctls[i].cur);
	n += scnprintf(s + n, sizeof(s) - n, " size=%d rate=%d h264=%d ctl=%u test=%d\n", sizes[d->commit.bFrameIndex - 1].h,
		(int)(10000000 / le32_to_cpu(d->commit.dwFrameInterval)), uvc_is_h264(&d->commit), d->ctl_seq, UVC_TEST);
	if (len < n)
		n = len;
	if (copy_to_user(buf, s, n))
		return -EFAULT;
	*ppos += n;
	return n;
}

static int uvc_open(struct inode *i, struct file *f) { return 0; }
static int uvc_release(struct inode *i, struct file *f) { return 0; }

/* ---- cooperative start: Sony's app keeps running and keeps its fd ---- */

static __u8 vc_cs[13 + 18 + 12 + 9];             /* filled in at load */
/* header, H.264 format with one size and its colours if offered, MJPEG format, one frame descriptor for each size,
 * colours; filled in at load */
static __u8 vs_cs[15 + 28 + 30 + 6 + 11 + N_SIZES * (26 + 4 * N_RATES) + 6];
/* 5th field = TX FIFO buffer count, must be >= 1 */
static usb_gadget_if_table_element vs_ep = { 0x81, 0x02, 512, 0, 2, 0, 0, 0 };
/* The name computers show for the webcam (UTF-16) */
#define STR_NAME 1
#define STR_MAKER 2
static __le16 name_text[] = { 'N','E','X','-','6',' ','W','e','b','c','a','m' };
static __le16 maker_text[] = { 'S','o','n','y' };
static usb_gadget_string_desc strings[] = {
	{ STR_NAME, sizeof(name_text), name_text },
	{ STR_MAKER, sizeof(maker_text), maker_text },
};
static usb_gadget_langid_table languages = { 0x0409, 2, strings };
static usb_gadget_if_table vc_alt = { 0, 0, 0, 0x0E, 0x01, 0, STR_NAME, sizeof(vc_cs), vc_cs };
static usb_gadget_if_table vs_alt = { 0, 1, &vs_ep, 0x0E, 0x02, 0, 0, 0, vs_cs };
static usb_gadget_interface_desc ifaces[2] = { { 0, 1, &vc_alt }, { 1, 1, &vs_alt } };
static usb_gadget_ia_desc iad = { 0, 2, 0x0E, 0x03, 0x00, STR_NAME };
static usb_gadget_config_desc cfg = { 0, 1, 2, ifaces, 0, 0x80, 0xFA, 0, 1, &iad };
static usb_gadget_desc_table dtbl;

static void put32(__u8 *p, u32 v) { p[0]=v; p[1]=v>>8; p[2]=v>>16; p[3]=v>>24; }

static __u8 *put(__u8 *p, const void *from, int len)
{
	memcpy(p, from, len);
	return p + len;
}

static void uvc_build_tree(void)
{
	/* UVC 1.1 is the first version with H.264, UVC 1.0 is what is known to work everywhere for MJPEG */
	static const __u8 vc[] = {
		13, 0x24, 0x01, 0x00,0x01, 51,0x00, 0x00,0x60,0xE3,0x16, 1, 1,
		18, 0x24, 0x02, UVC_CT_ID, 0x01,0x02, 0x00, 0x00,
		0x00,0x00, 0x00,0x00, 0x00,0x00, 3, UVC_CT_CONTROLS & 0xFF, UVC_CT_CONTROLS >> 8 & 0xFF, UVC_CT_CONTROLS >> 16,
	}, pu[] = {
		11, 0x24, 0x05, UVC_PU_ID, UVC_CT_ID, 0x00,0x00, 2, UVC_PU_CONTROLS & 0xFF, UVC_PU_CONTROLS >> 8, 0x00, 0x00,
	}, ot[] = {
		9, 0x24, 0x03, 0x02, 0x01,0x01, 0x00, UVC_PU_ID, 0x00,
	}, head[] = {
		13, 0x24, 0x01, 1, 0,0, 0x81, 0x00, 2, 0, 0,0, 1, 0, 0,
	}, avc[] = {
		28, 0x24, 0x10, 1, 1, 'H','2','6','4', 0,0,0x10,0, 0x80,0, 0,0xAA,0,0x38,0x9B,0x71, 16, 1, 0,0, 0, 0, 1,
	}, jpeg[] = {
		11, 0x24, 0x06, 1, N_SIZES, 0x01, 1, 0,0, 0, 0,
	}, colours[] = { 6, 0x24, 0x0D, 1, 1, 4 };
	__u8 *f;
	int i, n;

	f = put(vc_cs, vc, sizeof(vc));
	vc_cs[3] = h264 ? 0x10 : 0x00;           /* bcdUVC */
	f[0] = 11 + h264;
	f = put(f + 1, pu + 1, 10 + h264);
	f = put(f, ot, sizeof(ot));
	vc_cs[5] = f - vc_cs;
	vc_alt.class_specific_interface_desc_size = f - vc_cs;

	f = put(vs_cs, head, 14 + h264);         /* one byte for each format at the end */
	vs_cs[0] = 14 + h264;
	vs_cs[3] = 1 + h264;
	if (h264) {
		f = put(f, avc, sizeof(avc));
		memset(f, 0, 30);
		f[0] = 30; f[1] = 0x24; f[2] = 0x11; f[3] = 1;
		f[5] = 1920 & 255; f[6] = 1920 >> 8;
		f[7] = 1080 & 255; f[8] = 1080 >> 8;
		put32(f + 9, 24000000);
		put32(f + 13, 28000000);
		put32(f + 17, 10000000 / hz);
		f[21] = 1;
		put32(f + 26, 10000000 / hz);
		f = put(f + 30, colours, sizeof(colours));
	}
	f = put(f, jpeg, sizeof(jpeg));
	f[3 - (int)sizeof(jpeg)] = 1 + h264;
	for (i = 0; i < N_SIZES; i++, f += f[0]) {
		f[1] = 0x24; f[2] = 0x07; f[3] = i + 1; f[4] = 0;
		f[5] = sizes[i].w; f[6] = sizes[i].w >> 8;
		f[7] = sizes[i].h; f[8] = sizes[i].h >> 8;
		put32(f + 9, 0x11940000);
		put32(f + 13, 0x11940000);
		put32(f + 17, sizes[i].w * sizes[i].h * 2);
		put32(f + 21, 10000000 / rates[i][0]);
		for (n = 0; n < N_RATES && rates[i][n]; n++)
			put32(f + 26 + 4 * n, 10000000 / rates[i][n]);
		f[25] = n;
		f[0] = 26 + 4 * n;
	}
	f = put(f, colours, sizeof(colours));
	n = f - vs_cs;
	vs_cs[4] = n; vs_cs[5] = n >> 8;
	vs_alt.class_specific_interface_desc_size = n;
	dtbl.hs.us_bcd_usb = 0x0200;
	dtbl.hs.uc_class = 0xEF;
	dtbl.hs.uc_sub_class = 0x02;
	dtbl.hs.uc_protocol = 0x01;
	dtbl.hs.uc_num_config = 1;
	dtbl.hs.configurations = &cfg;
	dtbl.lsfs = dtbl.hs;
	dtbl.us_id_vendor = 0x054C;
	dtbl.us_id_product = 0x0902;
	dtbl.us_bcd_device = 0x0110 + h264;      /* so that computers do not mix up the two */
	dtbl.uc_default_attributes = 0x80;
	dtbl.uc_manufacturer_str = STR_MAKER;
	dtbl.uc_product_str = STR_NAME;
	dtbl.uc_num_langids = 1;
	dtbl.langids = &languages;
}

/* the core copies its arguments with copy_from_user: allow kernel pointers */
static int core_call(unsigned long addr, unsigned int cmd, void *arg)
{
	int (*fn)(struct inode *, struct file *, unsigned int, unsigned long) =
		(void *)addr;
	mm_segment_t old = get_fs();
	int rc;
	set_fs(KERNEL_DS);
	rc = fn(NULL, NULL, cmd, (unsigned long)arg);
	set_fs(old);
	return rc;
}

#define gc_call(cmd, arg) core_call(gc_ioctl, cmd, arg)
#define otg_call(cmd) core_call(otg_ioctl, cmd, NULL)

/* While registered the core holds a pointer to us: pin the module. */
static int uvc_register(struct uvc_dev *d)
{
	int rc;
	if (d->registered)
		return 0;
	if (!try_module_get(THIS_MODULE))
		return -ENODEV;
	rc = usb_gadgetcore_register_driver(&d->fdrv);
	if (!rc) {
		rc = usb_gadgetcore_register_driver(&d->vcdrv);
		if (rc)
			usb_gadgetcore_unregister_driver(&d->fdrv);
	}
	if (rc)
		module_put(THIS_MODULE);
	else
		d->registered = 1;
	return rc;
}

static int uvc_unregister(struct uvc_dev *d)
{
	int rc;
	if (!d->registered)
		return 0;
	rc = usb_gadgetcore_unregister_driver(&d->fdrv);
	if (rc)
		return rc;               /* core running: still listed, stay pinned */
	usb_gadgetcore_unregister_driver(&d->vcdrv);
	d->registered = 0;
	module_put(THIS_MODULE);
	return 0;
}

/* Windows takes the two interfaces for one webcam only if an interface association comes before them. Sony's core
 * accepts one in its table but never sends it. So add it to the configuration on its way out: the core's setup
 * function is a pointer in RAM, and is replaced only while the webcam is connected. */
#define CORE_BUF 256                             /* size of the core's buffer for these answers */
static struct usb_gadget_driver *core_drv;
static int (*core_setup)(struct usb_gadget *, const struct usb_ctrlrequest *);
static const struct usb_ep_ops *ep0_ops;
static struct usb_ep_ops ep0_iad_ops;
static u16 asked_len;

static int iad_queue(struct usb_ep *ep, struct usb_request *req, gfp_t gfp)
{
	static const u8 assoc[] = { 8, 0x0B, 0, 2, 0x0E, 0x03, 0x00, STR_NAME };
	u8 *b = req->buf;
	int n = b[2] | b[3] << 8;

	if (b[0] == 9 && b[9] == 9 && b[10] == 4 && n + (int)sizeof(assoc) <= CORE_BUF) {
		memmove(b + 9 + sizeof(assoc), b + 9, n - 9);
		memcpy(b + 9, assoc, sizeof(assoc));
		n += sizeof(assoc);
		b[2] = n;
		b[3] = n >> 8;
		req->length = min_t(int, asked_len, n);
		req->zero = n < asked_len && n % ep->maxpacket == 0;
	}
	return ep0_ops->queue(ep, req, gfp);
}

static int iad_setup(struct usb_gadget *g, const struct usb_ctrlrequest *ctrl)
{
	int rc, type = le16_to_cpu(ctrl->wValue) >> 8;

	if (ctrl->bRequestType != 0x80 || ctrl->bRequest != USB_REQ_GET_DESCRIPTOR ||
	    (type != USB_DT_CONFIG && type != USB_DT_OTHER_SPEED_CONFIG))
		return core_setup(g, ctrl);
	asked_len = le16_to_cpu(ctrl->wLength);
	ep0_ops = g->ep0->ops;
	ep0_iad_ops = *ep0_ops;
	ep0_iad_ops.queue = iad_queue;
	g->ep0->ops = &ep0_iad_ops;              /* the core queues its answer before it returns */
	rc = core_setup(g, ctrl);
	g->ep0->ops = ep0_ops;
	return rc;
}

/* The core's struct usb_gadget_driver is static: look for it in the kernel's data by its name, speed and code address.
 * What counts is the second one with the same functions: the copy the core's wrapper made at start and calls. */
static void iad_find(void)
{
	static u32 page[1024 + 8];
	static const char name[] = "usb_gadgetcore";
	char *at = (char *)((unsigned long)&init_task & PAGE_MASK);
	char text[sizeof(name)];
	u32 setup = 0;
	int i, n;

	for (n = 0; n < 1024 && !core_drv; n++, at += PAGE_SIZE) {
		if (probe_kernel_read(page, at, sizeof(page)))
			return;
		for (i = 0; i < 1024; i++) {     /* name, speed, bind, unbind, setup */
			if (page[i + 1] != USB_SPEED_HIGH || page[i] < PAGE_OFFSET ||
			    page[i + 4] - (gc_ioctl - 0x10000) >= 0x20000 ||
			    page[i + 2] - (gc_ioctl - 0x10000) >= 0x20000 ||
			    probe_kernel_read(text, (void *)page[i], sizeof(text)) || memcmp(text, name, sizeof(name)))
				continue;
			if (!setup) {
				setup = page[i + 4];
			} else if (page[i + 4] == setup) {
				core_drv = (void *)(at + 4 * i);
				return;
			}
		}
	}
}

static void iad_on(void)
{
	if (!core_drv || core_setup)
		return;
	core_setup = core_drv->setup;
	core_drv->setup = iad_setup;
}

static void iad_off(void)
{
	if (!core_setup)
		return;
	core_drv->setup = core_setup;
	core_setup = NULL;
}

static int coop_active;

/* Only ever starts on an idle port. Never stops a gadget Sony has running
 * (-EBUSY) and never replaces an event handle Sony installed (-EALREADY). */
static int uvc_coop_start(struct uvc_dev *d)
{
	struct usb_gadgetcore_probe_info pi;
	struct usb_gadgetcore_start_info si;
	int rc;

	if (!gc_ioctl || !otg_ioctl)
		return -ENOSYS;
	if (coop_active)
		return 0;
	uvc_unregister(d);               /* so register re-tests that it is idle */
	if (d->registered)
		return -EBUSY;
	rc = uvc_register(d);
	if (rc)
		return rc;
	/* The controller is powered down in idle mode: starting a gadget there
	 * rebooted the camera. Enter gadget mode first, as Sony does. This fails
	 * unless the controller is idle, and then we must not go on. */
	rc = otg_call(USB_IOC_OTGCORE_START_GADGET);
	if (rc) {
		uvc_unregister(d);
		return rc == -EBUSY ? -EAGAIN : rc;
	}
	memset(&pi, 0, sizeof(pi));
	pi.hndl = 1;                     /* null callbacks: no events are queued */
	rc = gc_call(USB_IOC_GADGETCORE_PROBE, &pi);
	if (rc) {
		otg_call(USB_IOC_OTGCORE_IDLE);
		uvc_unregister(d);
		return rc == -EBUSY ? -EALREADY : rc;
	}
	memset(&si, 0, sizeof(si));
	si.desc_tbl = &dtbl;
	iad_on();
	rc = gc_call(USB_IOC_GADGETCORE_START, &si);
	printk(KERN_INFO DRV ": coop start rc=%d\n", rc);
	if (rc) {
		iad_off();
		gc_call(USB_IOC_GADGETCORE_REMOVE, NULL);
		otg_call(USB_IOC_OTGCORE_IDLE);
		uvc_unregister(d);
		return rc;
	}
	coop_active = 1;
	return 0;
}

static int uvc_coop_stop(struct uvc_dev *d)
{
	if (!coop_active)
		return 0;
	gc_call(USB_IOC_GADGETCORE_STOP, NULL);
	iad_off();
	gc_call(USB_IOC_GADGETCORE_REMOVE, NULL);
	otg_call(USB_IOC_OTGCORE_IDLE);
	coop_active = 0;
	return uvc_unregister(d);
}

/* Which formats the computer may choose from. Only while the webcam is not connected. */
static int uvc_offer(struct uvc_dev *d, int with_h264)
{
	if (coop_active)
		return -EBUSY;
	if (with_h264 && !h_ctl)
		return -ENODEV;
	h264 = with_h264;
	uvc_build_tree();
	uvc_fill_streaming_control(&d->probe, 1, 1, 0);
	uvc_fill_streaming_control(&d->commit, 1, 1, 0);
	d->ctl_seq++;
	return 0;
}

/* 1 = port idle, 0 = a gadget is running */
static int uvc_port_idle(struct uvc_dev *d)
{
	int rc;
	if (d->registered)
		return -EINVAL;
	rc = uvc_register(d);
	if (rc)
		return rc == -EBUSY ? 0 : rc;
	uvc_unregister(d);
	return 1;
}

/* ioctl: register / unregister the gadget-core function driver on demand.
 * (register only succeeds when the gadget core is stopped, i.e. after the
 *  USB port has been taken over in normal mode.) */
#define UVC_IOC_REGISTER   1
#define UVC_IOC_UNREGISTER 2
#define UVC_IOC_STATUS     3
#define UVC_IOC_COOP_START 10
#define UVC_IOC_COOP_STOP  11
#define UVC_IOC_PORT_IDLE  12

static int uvc_ioctl(struct inode *inode, struct file *f, unsigned int cmd, unsigned long arg)
{
	struct uvc_dev *d = the_dev;
	int rc;
	switch (cmd) {
	case UVC_IOC_REGISTER:
		rc = uvc_register(d);
		printk(KERN_INFO DRV ": register on demand rc=%d\n", rc);
		return rc;
	case UVC_IOC_UNREGISTER:
		return uvc_unregister(d);
	case UVC_IOC_COOP_START:
	case UVC_IOC_COOP_STOP:
	case UVC_IOC_PORT_IDLE:
		mutex_lock(&d->io_mutex);
		rc = cmd == UVC_IOC_COOP_START ? uvc_coop_start(d) :
		     cmd == UVC_IOC_COOP_STOP ? uvc_coop_stop(d) : uvc_port_idle(d);
		mutex_unlock(&d->io_mutex);
		return rc;
	case UVC_IOC_STATUS:
		return d->registered | (d->started << 1) | (d->in_ep ? 4 : 0);
	}
	return -ENOTTY;
}

static const struct file_operations uvc_fops = {
	.owner = THIS_MODULE,
	.open = uvc_open,
	.release = uvc_release,
	.write = uvc_write,
	.read = uvc_read,
	.ioctl = uvc_ioctl,
};

/* ---- gadget core function-driver callbacks ---- */

static void uvc_start(struct usb_gadget_func_driver *fd, unsigned char alt,
		      struct usb_gadget_ep_list ep_list)
{
	struct uvc_dev *d = container_of(fd, struct uvc_dev, fdrv);
	unsigned long flags;
	int i;

	spin_lock_irqsave(&d->lock, flags);
	d->c_start++;
	d->in_ep = NULL;
	/* VS interface defines exactly one bulk IN endpoint */
	if (ep_list.num_ep > 0)
		d->in_ep = ep_list.ep[0];
	(void)i;
	d->started = 1;
	if (!d->in_req && d->in_ep)
		d->in_req = usb_ep_alloc_request(d->in_ep, GFP_ATOMIC);
	if (d->in_req) {
		d->in_req->dma = (dma_addr_t)0;
	}
	d->frame_sent = 0;
	spin_unlock_irqrestore(&d->lock, flags);
	printk(KERN_INFO DRV ": start alt=%d in_ep=%p\n", alt, d->in_ep);
}

static void uvc_stop(struct usb_gadget_func_driver *fd)
{
	struct uvc_dev *d = container_of(fd, struct uvc_dev, fdrv);
	unsigned long flags;

	spin_lock_irqsave(&d->lock, flags);
	d->started = 0;
	d->host_streaming = 0;
	d->pending_len = 0;
	spin_unlock_irqrestore(&d->lock, flags);
	uvc_flush(d);
	spin_lock_irqsave(&d->lock, flags);
	d->in_flight = 0;
	d->in_ep = NULL;
	spin_unlock_irqrestore(&d->lock, flags);
	printk(KERN_INFO DRV ": stop\n");
}

/* Hosts have no "stop" request for a bulk stream; they clear the endpoint's
 * halt instead. Drop what is queued and reset the data toggle. Streaming stays
 * enabled, in case a host does this right after COMMIT and then reads. */
static int uvc_ep_clear_halt(struct usb_gadget_func_driver *fd, struct usb_ep *ep)
{
	struct uvc_dev *d = container_of(fd, struct uvc_dev, fdrv);
	int rc;

	d->c_halt++;
	uvc_flush(d);
	rc = usb_ep_clear_halt(ep);
	return rc ? USB_GADGETCORE_STALL : 0;
}

/* one request for all control answers: control transfers never overlap */
static struct usb_request *uvc_ep0_request(struct uvc_dev *d, struct usb_ep *ep0)
{
	struct usb_request *r;

	d->ep0 = ep0;
	if (!d->ep0req)
		d->ep0req = usb_ep_alloc_request(ep0, GFP_ATOMIC);
	r = d->ep0req;
	if (r && !r->buf)
		r->buf = kmalloc(EP0_BUFSZ, GFP_ATOMIC);
	return r && r->buf ? r : NULL;
}

/* COMMIT means the host is about to stream: enable transmission with the next
 * picture (not before this point). A staged one may have the old size. */
static void uvc_begin(struct uvc_dev *d)
{
	unsigned long flags;

	spin_lock_irqsave(&d->lock, flags);
	d->c_commit++;
	d->pending_len = 0;
	if (!d->in_flight)
		d->frame_len = d->frame_sent = 0;
	d->host_streaming = 1;
	h_again = 1;
	spin_unlock_irqrestore(&d->lock, flags);
}

static void uvc_ep0_complete(struct usb_ep *ep, struct usb_request *req)
{
}

/* the computer proposed (probe) or chose (commit) a picture size */
static void uvc_set_complete(struct usb_ep *ep, struct usb_request *req)
{
	struct uvc_dev *d = req->context;
	struct uvc_streaming_control *c = req->buf;
	u32 interval;
	int n, format;

	if (req->status || req->actual < 8)
		return;
	n = c->bFrameIndex;
	format = c->bFormatIndex;
	interval = le32_to_cpu(c->dwFrameInterval);
	uvc_fill_streaming_control(&d->probe, format, n, interval);
	if (d->committing) {
		uvc_fill_streaming_control(&d->commit, format, n, interval);
		d->ctl_seq++;
		uvc_begin(d);
	}
}

static void vc_start(struct usb_gadget_func_driver *fd, unsigned char alt,
		     struct usb_gadget_ep_list ep_list) { }
static void vc_stop(struct usb_gadget_func_driver *fd) { }

static void vc_get_complete(struct usb_ep *ep, struct usb_request *req) { }

static void vc_set_complete(struct usb_ep *ep, struct usb_request *req)
{
	struct uvc_dev *d = req->context;
	struct uvc_ctl *c = d->setting;
	u8 *b;
	s32 v;
	int i, n;

	d->setting = NULL;
	if (!c || req->status || req->actual < c->len)
		return;
	for (i = 0; i < N_CTLS; i++) {
		if (ctls[i].unit != c->unit || ctls[i].cs != c->cs)
			continue;
		b = (u8 *)req->buf + ctls[i].at;
		n = c->len == 8 ? 4 : c->len;
		v = n == 1 ? b[0] : n == 2 ? (s16)(b[0] | b[1] << 8) :
			(s32)(b[0] | b[1] << 8 | b[2] << 16 | (u32)b[3] << 24);
		v /= ctls[i].scale;
		if (ctls[i].res == 0x0F && v != 1 && v != 2 && v != 4 && v != 8)
			return;          /* not an exposure mode */
		ctls[i].cur = v < ctls[i].min ? ctls[i].min : v > ctls[i].max ? ctls[i].max : v;
	}
	d->ctl_seq++;
}

/* Requests to the control interface: wIndex high byte = unit, wValue high byte = control */
static int vc_class(struct usb_gadget_func_driver *fd,
		    const struct usb_ctrlrequest *ctrl, struct usb_ep *ep0)
{
	struct uvc_dev *d = container_of(fd, struct uvc_dev, vcdrv);
	u8 cs = le16_to_cpu(ctrl->wValue) >> 8, unit = le16_to_cpu(ctrl->wIndex) >> 8;
	u16 wLength = le16_to_cpu(ctrl->wLength);
	struct usb_request *r = uvc_ep0_request(d, ep0);
	struct uvc_ctl *c = NULL;
	int i, len, v, req = ctrl->bRequest;
	u8 *b;

	if (!r)
		return USB_GADGETCORE_STALL;
	b = r->buf;
	r->context = d;
	r->complete = vc_get_complete;
	if (unit == 0 && cs == 2 && (ctrl->bRequestType & 0x80)) {
		b[0] = ctrl->bRequest == UVC_GET_INFO ? 1 : d->vc_error;
		len = 1;
		goto send;
	}
	for (i = 0; i < N_CTLS; i++)
		if (ctls[i].unit == unit && ctls[i].cs == cs)
			c = &ctls[i];
	if (!c) {
		d->vc_error = 6;         /* invalid control */
		return USB_GADGETCORE_STALL;
	}
	len = c->len;
	switch (req) {
	case UVC_SET_CUR:
		if (wLength != len) {
			d->vc_error = 7;
			return USB_GADGETCORE_STALL;
		}
		d->setting = c;
		r->complete = vc_set_complete;
		goto send;
	case UVC_GET_INFO:
		b[0] = 3;
		len = 1;
		goto send;
	case UVC_GET_LEN:
		b[0] = len;
		b[1] = 0;
		len = 2;
		goto send;
	case UVC_GET_CUR: case UVC_GET_MIN: case UVC_GET_MAX: case UVC_GET_RES: case UVC_GET_DEF:
		break;
	default:
		d->vc_error = 7;         /* invalid request */
		return USB_GADGETCORE_STALL;
	}
	for (i = 0; i < N_CTLS; i++) {
		c = &ctls[i];
		if (c->unit != unit || c->cs != cs)
			continue;
		v = req == UVC_GET_CUR ? c->cur : req == UVC_GET_MIN ? c->min : req == UVC_GET_MAX ? c->max :
			req == UVC_GET_RES ? c->res : c->def;
		v *= c->scale;
		b[c->at] = v;
		b[c->at + 1] = v >> 8;
		b[c->at + 2] = v >> 16;
		b[c->at + 3] = v >> 24;
	}
send:
	d->vc_error = 0;
	r->length = len < wLength ? len : wLength;
	return usb_ep_queue(ep0, r, GFP_ATOMIC) ? USB_GADGETCORE_STALL : 0;
}

#ifdef TEST_ACCESS
/*
 * Only in test builds (make TEST_ACCESS=1), never in the released app: lets the
 * computer run commands on the camera while the webcam is on, even if the app hangs.
 * vendor request 1 OUT to interface 1: a shell command, run as root.
 * vendor request 2 IN: what was written to minor 1 of the device, at wValue * 512.
 * vendor request 3 IN: number of bytes written so far (4) and commands still running (4).
 */
#define T_CMD 1000
#define T_OUT (4 << 20)
static char t_cmd[T_CMD + 1], t_run[T_CMD + 1];
static u8 *t_out;
static u32 t_len;
static volatile int t_busy;
static u8 *t_ep0;                       /* the controller copies by DMA: not module memory */
static struct usb_request *t_req;

static void t_work(struct work_struct *w)
{
	char *argv[] = { "/bin/sh", "-c", t_run, NULL };
	char *envp[] = { "PATH=/usr/bin:/bin:/usr/sbin:/sbin:/android/system/bin", "HOME=/", NULL };
	int rc;

	memcpy(t_run, t_cmd, sizeof(t_run));
	rc = call_usermodehelper(argv[0], argv, envp, UMH_WAIT_PROC);
	if (rc)
		printk(KERN_INFO DRV ": test command rc=%d\n", rc);
	t_busy = 0;
}
static DECLARE_WORK(t_w, t_work);
static struct workqueue_struct *t_wq;

static void t_done(struct usb_ep *ep, struct usb_request *req)
{
	if (req->context && !req->status && req->actual && !t_busy) {
		u32 n = min_t(u32, req->actual, T_CMD);

		memcpy(t_cmd, t_ep0, n);
		t_cmd[n] = 0;
		t_busy = 1;
		t_len = 0;
		queue_work(t_wq, &t_w);
	}
}

static int uvc_vendor(struct usb_gadget_func_driver *fd,
		      const struct usb_ctrlrequest *ctrl, struct usb_ep *ep0)
{
	u16 len = le16_to_cpu(ctrl->wLength), at = le16_to_cpu(ctrl->wValue);
	u32 n = 0;

	if (!t_req)
		t_req = usb_ep_alloc_request(ep0, GFP_ATOMIC);
	if (!t_req)
		return USB_GADGETCORE_STALL;
	t_req->buf = t_ep0;
	t_req->dma = 0;
	t_req->complete = t_done;
	t_req->context = NULL;
	switch (ctrl->bRequest) {
	case 1:
		if (t_busy || len > T_CMD)
			return USB_GADGETCORE_STALL;
		t_req->context = t_ep0;
		n = len;
		break;
	case 2:
		if (at * 512 < t_len)
			n = min_t(u32, min_t(u32, len, 512), t_len - at * 512);
		memcpy(t_ep0, t_out + at * 512, n);
		break;
	case 3:
		((u32 *)t_ep0)[0] = t_len;
		((u32 *)t_ep0)[1] = t_busy;
		n = 8;
		break;
	default:
		return USB_GADGETCORE_STALL;
	}
	t_req->length = n;
	t_req->zero = n < len && n && n % 64 == 0;
	return usb_ep_queue(ep0, t_req, GFP_ATOMIC) ? USB_GADGETCORE_STALL : 0;
}

static ssize_t t_write(const char __user *buf, size_t len)
{
	u32 n = min_t(u32, len, T_OUT - t_len);

	if (n && copy_from_user(t_out + t_len, buf, n))
		return -EFAULT;
	t_len += n;
	return len;
}
#endif

static int uvc_class(struct usb_gadget_func_driver *fd,
		     const struct usb_ctrlrequest *ctrl, struct usb_ep *ep0)
{
	struct uvc_dev *d = container_of(fd, struct uvc_dev, fdrv);
	u8 req = ctrl->bRequest;
	u8 cs = le16_to_cpu(ctrl->wValue) >> 8;
	u16 wLength = le16_to_cpu(ctrl->wLength);
	struct usb_request *r;
	int len;

	r = uvc_ep0_request(d, ep0);
	if (!r)
		return USB_GADGETCORE_STALL;

	/* diagnostic read: GET on reserved selector 0x03 returns internal state.
	 * host: bmRequestType 0xA1, bRequest 0x81, wValue 0x0300, wIndex 1 */
	if (cs == 0x03) {
		u8 *p = r->buf;
		p[0] = (d->in_ep ? 1 : 0) | (d->started ? 2 : 0) |
		       (d->in_flight ? 4 : 0) | (d->registered ? 8 : 0) |
		       (d->host_streaming ? 16 : 0);
		*(u32 *)(p + 1)  = d->c_start;
		*(u32 *)(p + 5)  = d->c_write;
		*(u32 *)(p + 9)  = d->c_queue;
		*(u32 *)(p + 13) = d->c_complete;
		*(u32 *)(p + 17) = d->c_commit;
		*(u32 *)(p + 21) = d->frame_len;
		*(s32 *)(p + 25) = d->last_qrc;
		*(s32 *)(p + 29) = d->last_cstat;
		len = 33;
		if (len > wLength) len = wLength;
		r->length = len;
		r->complete = uvc_ep0_complete;
		r->context = d;
		usb_ep_queue(ep0, r, GFP_ATOMIC);
		return 0;
	}

	if (cs != UVC_VS_PROBE_CONTROL && cs != UVC_VS_COMMIT_CONTROL)
		return USB_GADGETCORE_STALL;

	if (req == UVC_SET_CUR) {
		/* receive host's chosen control block on ep0 OUT */
		len = wLength;
		if (len > EP0_BUFSZ)
			len = EP0_BUFSZ;
		r->length = len;
		r->complete = uvc_set_complete;
		r->context = d;
		d->committing = cs == UVC_VS_COMMIT_CONTROL;
		if (d->committing)
			uvc_flush(d);    /* never start with an old picture */
		usb_ep_queue(ep0, r, GFP_ATOMIC);
		return 0;
	}

	/* GET_* : reply with our streaming control */
	switch (req) {
	case UVC_GET_LEN:
		((u8 *)r->buf)[0] = CONTROL_LEN;
		((u8 *)r->buf)[1] = 0;
		len = 2;
		break;
	case UVC_GET_INFO:
		((u8 *)r->buf)[0] = 0x03; /* GET/SET supported */
		len = 1;
		break;
	default: /* GET_CUR/MIN/MAX/RES/DEF */
		len = CONTROL_LEN;
		memcpy(r->buf, cs == UVC_VS_COMMIT_CONTROL ? &d->commit : &d->probe, len);
		break;
	}
	if (len > wLength)
		len = wLength;
	r->length = len;
	r->complete = uvc_ep0_complete;
	r->context = d;
	usb_ep_queue(ep0, r, GFP_ATOMIC);
	return 0;
}

static int __init uvc_init(void)
{
	struct uvc_dev *d;
	int rc, i;

	direct_on();
	if (hz == 60) {
		rates[0][0] = rates[1][0] = 30;
	} else if (hooked) {
		rates[1][0] = 50;
		rates[1][1] = 25;
	}
	uvc_build_tree();
	d = kzalloc(sizeof(*d), GFP_KERNEL);
	if (!d) {
		direct_off();
		return -ENOMEM;
	}
	spin_lock_init(&d->lock);
	mutex_init(&d->io_mutex);
	uvc_fill_streaming_control(&d->probe, 1, 1, 0);
	uvc_fill_streaming_control(&d->commit, 1, 1, 0);
	for (rc = 0; rc < 3; rc++)
		d->bufs[rc] = (u8 *)__get_free_pages(GFP_KERNEL | __GFP_REPEAT, BUF_ORDER);
	if (!d->bufs[0] || !d->bufs[1] || !d->bufs[2]) { rc = -ENOMEM; goto fail; }
	d->frame = d->bufs[0];
	d->pending = d->bufs[1];
	d->spare = d->bufs[2];

	/* char device */
	rc = alloc_chrdev_region(&d->devno, 0, 2, DRV);
	printk(KERN_INFO DRV ": alloc_chrdev_region rc=%d\n", rc);
	if (rc) goto fail;
	cdev_init(&d->cdev, &uvc_fops);
	d->cdev.owner = THIS_MODULE;
	rc = cdev_add(&d->cdev, d->devno, 2);
	printk(KERN_INFO DRV ": cdev_add rc=%d\n", rc);
	if (rc) { unregister_chrdev_region(d->devno, 2); goto fail; }

	/* function driver */
	d->fdrv.function = DRV;
	d->fdrv.config = UVC_CONFIG_NUM;
	d->fdrv.interface = UVC_VS_INTERFACE;
	d->fdrv.start = uvc_start;
	d->fdrv.stop = uvc_stop;
	d->fdrv.class = uvc_class;
#ifdef TEST_ACCESS
	d->fdrv.vendor = uvc_vendor;
	t_out = vmalloc(T_OUT);
	t_ep0 = kmalloc(1024, GFP_KERNEL);
	t_wq = create_singlethread_workqueue("uvctest");
	if (!t_out || !t_ep0 || !t_wq) { rc = -ENOMEM; goto fail; }
#endif
	d->fdrv.ep_clear_halt = uvc_ep_clear_halt;

	d->vcdrv.function = DRV "_control";
	d->vcdrv.config = UVC_CONFIG_NUM;
	d->vcdrv.interface = 0;
	d->vcdrv.start = vc_start;
	d->vcdrv.stop = vc_stop;
	d->vcdrv.class = vc_class;

	the_dev = d;
	if (gc_ioctl)
		iad_find();
	if (hooked && h_load())
		printk(KERN_INFO DRV ": no H.264\n");
	/* Registration happens only on demand, via ioctl. */
	printk(KERN_INFO DRV ": loaded; major %d; %d Hz gc_ioctl=%lx core=%p\n",
	       MAJOR(d->devno), hz, gc_ioctl, core_drv);
	return 0;
fail:
	direct_off();
	the_dev = NULL;
	for (i = 0; i < 3; i++)
		free_pages((unsigned long)d->bufs[i], BUF_ORDER);
	kfree(d);
	return rc;
}

static void __exit uvc_exit(void)
{
	struct uvc_dev *d = the_dev;
	int i;

	if (!d)
		return;
	/* not registered here: registration pins the module */
	direct_off();
	h_on = 0;
	h_unload();
	msleep(50);
	cdev_del(&d->cdev);
	unregister_chrdev_region(d->devno, 2);
	if (d->ep0req && d->ep0) {
		if (d->ep0req->buf) kfree(d->ep0req->buf);
		usb_ep_free_request(d->ep0, d->ep0req);
	}
#ifdef TEST_ACCESS
	destroy_workqueue(t_wq);
	vfree(t_out);
	kfree(t_ep0);
#endif
	for (i = 0; i < 3; i++)
		free_pages((unsigned long)d->bufs[i], BUF_ORDER);
	kfree(d);
	the_dev = NULL;
	printk(KERN_INFO DRV ": unregistered\n");
}

module_init(uvc_init);
module_exit(uvc_exit);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("minimal UVC VideoStreaming function driver for CXD4132 gadget core");
