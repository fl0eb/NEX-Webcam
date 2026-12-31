/* previewmem - give the camera's preview picture buffer more room, so live view can be 1920x1080.
 * The memory manager (dmm) has a table of buffers, each { kind, id, size, 0x10f, 0 }. The preview buffer
 * is entry 0x333 with 0x180000 bytes (enough for 1184x664); 0x224000 bytes behind it are unused. That is
 * 8 % short of 1920x1080, so the last two of the twelve JPEG buffers in front of it (0x32e, only the first
 * two or three are ever used) become small.
 * insmod previewmem.ko base=<dmm load address> len=<dmm size>   (both from /proc/modules)
 * Changes three values in RAM, only if the table looks exactly as expected. rmmod puts them back. */
#include <linux/module.h>
#include <linux/kernel.h>
#include <linux/uaccess.h>

#define ENTRY    0x333
#define OLD_SIZE 0x180000
#define NEW_SIZE 0x420000
#define JPEG       0x32e
#define JPEG_SIZE  0x40000
#define JPEG_SMALL 0x1000
#define NEXT     0x10f

static ulong base, len;
module_param(base, ulong, 0);
module_param(len, ulong, 0);
static u32 *where;

static int __init pm_init(void)
{
	u32 *p = (u32 *)base, *e = (u32 *)(base + len), v[3], *hit = NULL;
	int n = 0;

	if (!base || len < sizeof(v) || (base & 3))
		return -EINVAL;
	for (; p + 3 <= e; p++) {
		if (probe_kernel_read(v, p, sizeof(v)))
			continue;
		if (v[0] == ENTRY && v[2] == NEXT && (v[1] == OLD_SIZE || v[1] == NEW_SIZE)) {
			hit = p + 1;
			n++;
		}
	}
	if (n != 1) {
		printk(KERN_ERR "previewmem: %d matching entries, nothing changed\n", n);
		return -ENODEV;
	}
	if (hit[-6] != JPEG || hit[-11] != JPEG || hit[-5] != hit[-10] ||
	    (hit[-5] != JPEG_SIZE && hit[-5] != JPEG_SMALL)) {
		printk(KERN_ERR "previewmem: unexpected neighbours, nothing changed\n");
		return -ENODEV;
	}
	printk(KERN_INFO "previewmem: %p %08x -> %08x\n", hit, *hit, NEW_SIZE);
	hit[-5] = hit[-10] = JPEG_SMALL;
	*hit = NEW_SIZE;
	where = hit;
	return 0;
}

static void __exit pm_exit(void)
{
	if (where && *where == NEW_SIZE) {
		*where = OLD_SIZE;
		where[-5] = where[-10] = JPEG_SIZE;
	}
}

module_init(pm_init);
module_exit(pm_exit);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("Sony NEX-6: larger preview picture buffer");
