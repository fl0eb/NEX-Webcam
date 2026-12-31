/*
 * h264.c - part of usbg_uvc. Pictures from Sony's movie encoder, firmware 1.03 of the NEX-6 only.
 *
 * The encoder writes its video into a ring in memory and a table with one entry for each picture, and it wants to be
 * told how far that was read. Normally the recorder does this. Here the app starts the encoder without a recorder
 * (Movie.java), and this thread hands the pictures to USB. Nothing is written to the card.
 *
 * The memory lies in a part that Sony's software leaves unused in the movie modes.
 */
#define H_ES     0x94000000                      /* video ring */
#define H_ES_LEN 0x500000
#define H_AU     0x94800000                      /* sound ring, not used */
#define H_AU_LEN 0x80000
#define H_VT     0x94900000                      /* one entry of 13 words for each picture: +1 size, +4 kind */
#define H_AT     0x94903000                      /* the same for sound */
#define H_HS     0x94981000                      /* told by us: pictures read [0], sound read [1] */
#define H_AS     0x94982000                      /* told by the encoder: pictures written [1], sound written [2] */
#define H_OPEN   0x94a00000                      /* parameters of its two commands, see Movie.java */
#define H_START  0x94a01000
#define H_N      0x80                            /* entries, the counters go round */
#define H_KEY    0x10000                         /* kind: can be decoded without the pictures before */
#define H_LATE   25                              /* more waiting than this: the computer is too slow, go on with a key picture */

static u8 *h_es;
static volatile u32 *h_ctl;                      /* H_VT .. H_START */
#define H_WORDS(a) (h_ctl + ((a) - H_VT) / 4)
static struct task_struct *h_task;
static int h_on, h_key;                          /* h_key: wait for a key picture */
static u32 h_seen, h_read, h_at, h_part;         /* entries counted, entries sent, place of the next one, sent of it */
static u32 c_bad;                                /* not a picture where one should be */

/* For the start of the encoder */
static void h_prepare(void)
{
	static const u32 open[] = { H_ES, H_ES_LEN, H_AU, H_AU_LEN, 0, 0, H_VT, H_N, H_AT, H_N, H_HS, H_AS,
		0, 0, 1080 << 16 | 1920, 0, 0, 1, 0, 0, 0, 1 };
	static const u32 start[] = { 0x1020004, H_ES, H_AU, 1, 1, 1080 << 16 | 1920, 0x3011804, 0x780, 0, 0, 1,
		0x16698, 0x16698, 0x12a714, 0, 0, 0, 1, 0, 0, 0, 1 };
	int i;

	h_on = 0;
	for (i = 0; i < (H_START + 0x1000 - H_VT) / 4; i++)
		h_ctl[i] = 0;
	for (i = 0; i < ARRAY_SIZE(open); i++)
		H_WORDS(H_OPEN)[i] = open[i];
	for (i = 0; i < ARRAY_SIZE(start); i++)
		H_WORDS(H_START)[i] = start[i];
	h_seen = h_read = h_at = h_part = 0;
	h_key = 1;
	wmb();
}

static void h_next(u32 size)
{
	h_at = (h_at + size) % H_ES_LEN;
	h_read = (h_read + 1) % H_N;
	h_part = 0;
}

/* Fills the spare buffer with the next piece. Returns its length. */
static u32 h_copy(struct uvc_dev *d, u32 size)
{
	u32 n = min_t(u32, size - h_part, FRAME_MAX), from = (h_at + h_part) % H_ES_LEN, first = min_t(u32, n, H_ES_LEN - from);

	memcpy(d->spare + UVC_HDR_LEN, h_es + from, first);
	memcpy(d->spare + UVC_HDR_LEN + first, h_es, n - first);
	return n;
}

static void h_pass(struct uvc_dev *d)
{
	u32 written = H_WORDS(H_AS)[1] % H_N, size, kind, n;
	int skip;
	volatile u32 *e;

	rmb();
	H_WORDS(H_HS)[1] = H_WORDS(H_AS)[2];
	for (; h_seen != written; h_seen = (h_seen + 1) % H_N) {
		c_packed++;
		c_part += H_WORDS(H_VT)[h_seen * 13 + 1];
		c_kb += c_part >> 10;
		c_part &= 1023;
	}
	if (h_again) {                           /* the computer starts anew */
		h_again = 0;
		h_key = 1;
		while (h_read != written)
			h_next(H_WORDS(H_VT)[h_read * 13 + 1]);
	}
	while (h_read != written) {
		e = H_WORDS(H_VT) + h_read * 13;
		size = e[1];
		kind = e[4];
		if (size > H_ES_LEN / 2) {
			c_bad++;
			h_on = 0;                /* the app notices that no pictures come */
			break;
		}
		skip = !d->host_streaming || !uvc_is_h264(&d->commit);
		if (!skip && d->pending_len) {
			if ((written - h_read) % H_N <= H_LATE)
				break;           /* sent as soon as the present one is through */
			skip = 1;
		}
		if (skip || !size || (h_key && !(kind & H_KEY))) {
			if (size)
				h_key = 1;
			h_next(size);
			continue;
		}
		h_key = 0;
		mutex_lock(&d->io_mutex);
		n = h_copy(d, size);
		if (!h_part && (d->spare[UVC_HDR_LEN + 2] != 0 || d->spare[UVC_HDR_LEN + 3] != 1))
			c_bad++;
		h_part += n;
		uvc_stage(d, n, h_part == size);
		mutex_unlock(&d->io_mutex);
		if (h_part == size)
			h_next(size);
	}
	wmb();
	H_WORDS(H_HS)[0] = h_read;
}

static int h_run(void *x)
{
	struct sched_param p = { .sched_priority = 40 };

	sched_setscheduler(current, SCHED_FIFO, &p);
	while (!kthread_should_stop()) {
		/* one tick of the clock, 10 ms, or the end of a transfer */
		wait_event_timeout(h_wait, h_kick, h_on ? 1 : HZ);
		h_kick = 0;
		if (h_on && the_dev)
			h_pass(the_dev);
	}
	return 0;
}

static int h_load(void)
{
	h_es = (u8 *)ioremap_wc(H_ES, H_ES_LEN);
	h_ctl = (volatile u32 *)ioremap(H_VT, H_START + 0x1000 - H_VT);
	if (h_es && h_ctl)
		h_task = kthread_run(h_run, NULL, "uvc_h264");
	return h_task && !IS_ERR(h_task) ? 0 : -ENOMEM;
}

static void h_unload(void)
{
	if (h_task && !IS_ERR(h_task))
		kthread_stop(h_task);
	if (h_es)
		iounmap(h_es);
	if (h_ctl)
		iounmap((void *)h_ctl);
}
