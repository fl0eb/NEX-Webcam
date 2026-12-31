/* poke - change a few bytes in the memory of one running program, RAM only.
 * insmod poke.ko pid=N addr=0x... old=HEX|fnv:SUM new=HEX
 * Writes only if every old byte matches, or their checksum (32 bit FNV-1a, 8 hex digits, over as many bytes as new has). The program gets its own copy of the page, so neither the file
 * nor other programs see the change. Never stays loaded: insmod always reports an error, see dmesg. */
#include <linux/module.h>
#include <linux/kernel.h>
#include <linux/sched.h>
#include <linux/mm.h>
#include <linux/pagemap.h>
#include <linux/highmem.h>
#include <linux/smp.h>

#define MAX 1024
static int pid;
static ulong addr;
static char *old = "", *new = "";
module_param(pid, int, 0);
module_param(addr, ulong, 0);
module_param(old, charp, 0);
module_param(new, charp, 0);
static u8 a[MAX], b[MAX], now[MAX];

static int digit(char c)
{
	return c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : -1;
}

static int hex(const char *s, u8 *o)
{
	int n = 0;

	for (; s[0] && s[1] && n < MAX; s += 2, n++) {
		if (digit(s[0]) < 0 || digit(s[1]) < 0)
			return -1;
		o[n] = digit(s[0]) << 4 | digit(s[1]);
	}
	return *s ? -1 : n;
}

static u32 fnv(const u8 *p, int n)
{
	u32 h = 0x811c9dc5;

	while (n--)
		h = (h ^ *p++) * 0x01000193;
	return h;
}

static void sync_code(void *unused)
{
	asm volatile("mcr p15, 0, %0, c7, c14, 0\n"	/* clean and drop the data cache */
		     "mcr p15, 0, %0, c7, c10, 4\n"	/* wait */
		     "mcr p15, 0, %0, c7, c5, 0\n"	/* drop the instruction cache */
		     "mcr p15, 0, %0, c7, c5, 6\n"	/* and the branch targets */
		     "mcr p15, 0, %0, c7, c10, 4\n"
		     "mcr p15, 0, %0, c7, c5, 4\n" : : "r" (0) : "memory");
}

static int copy(struct task_struct *t, struct mm_struct *mm, u8 *buf, int n, int write)
{
	int done = 0;

	while (done < n) {
		ulong at = addr + done;
		int off = at & ~PAGE_MASK, part = min(n - done, (int)PAGE_SIZE - off);
		struct page *p;
		u8 *k;

		if (get_user_pages(t, mm, at, 1, write, 1, &p, NULL) != 1)
			return -EFAULT;
		k = kmap(p);
		if (write) {
			memcpy(k + off, buf + done, part);
			flush_dcache_page(p);
			set_page_dirty_lock(p);
		} else {
			memcpy(buf + done, k + off, part);
		}
		kunmap(p);
		page_cache_release(p);
		done += part;
	}
	return 0;
}

static int __init poke_init(void)
{
	int sum = !strncmp(old, "fnv:", 4), na = hex(old + 4 * sum, a), nb = hex(new, b), r = -EINVAL;
	struct task_struct *t;
	struct mm_struct *mm = NULL;
	u32 want = 0;

	if (sum && na == 4) {
		want = a[0] << 24 | a[1] << 16 | a[2] << 8 | a[3];
		na = nb;
	} else if (sum) {
		return -EINVAL;
	}
	if (na <= 0 || (nb && nb != na))
		return -EINVAL;
	rcu_read_lock();
	t = find_task_by_vpid(pid);
	if (t)
		mm = get_task_mm(t);
	rcu_read_unlock();
	if (!mm)
		return -ESRCH;
	on_each_cpu(sync_code, NULL, 1);
	down_read(&mm->mmap_sem);
	r = copy(t, mm, now, na, 0);
	if (!r && (sum ? fnv(now, na) != want : memcmp(now, a, na))) {
		printk(KERN_ERR "poke: %08lx holds other bytes, nothing changed: %02x%02x%02x%02x\n", addr,
		       now[0], now[1], now[2], now[3]);
		r = -EILSEQ;
	}
	if (!r && nb) {
		r = copy(t, mm, b, nb, 1);
		on_each_cpu(sync_code, NULL, 1);
	}
	up_read(&mm->mmap_sem);
	mmput(mm);
	if (!r)
		printk(KERN_INFO "poke: %08lx %d bytes %s\n", addr, na, nb ? "written" : "match");
	return r ? r : -EAGAIN;
}
module_init(poke_init);
MODULE_LICENSE("GPL");
