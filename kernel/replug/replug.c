/* replug - tell the camera's software that the USB cable was taken out and put back in.
 * insmod replug.ko notify=0x... [ms=1500]   (address of otg_core_notify, from /proc/kallsyms)
 * Used once at start: the camera looks at a cable that is already in before our part is ready.
 * Sends the same two messages the port driver sends, touches no hardware. Never stays loaded:
 * insmod always reports an error, see dmesg. */
#include <linux/module.h>
#include <linux/kernel.h>
#include <linux/delay.h>
#include <linux/usb/scd/usb_otg_control.h>

static ulong notify;
static int ms = 1500;
module_param(notify, ulong, 0);
module_param(ms, int, 0);

static int __init replug_init(void)
{
	int (*tell)(union usb_otg_event *) = (void *)notify;
	union usb_otg_event e;
	int a, b;

	if (!notify)
		return -EINVAL;
	memset(&e, 0, sizeof(e));
	e.type = USB_OTG_EVENT_TYPE_VBUS;
	e.vbus.vbus_stat = USB_OTG_VBUS_STAT_OFF;
	a = tell(&e);
	msleep(clamp(ms, 100, 10000));
	e.vbus.vbus_stat = USB_OTG_VBUS_STAT_VALID;
	b = tell(&e);
	printk(KERN_INFO "replug: out %d, in %d\n", a, b);
	return -EAGAIN;
}
module_init(replug_init);
MODULE_LICENSE("GPL");
