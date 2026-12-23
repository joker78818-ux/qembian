/*
 * Nokia C6-01 (RM-718, Series 80-style slide-out QWERTY on Symbian^3 / EKA2) bring-up board:
 * -M nokiac6. docs/devices/nokia-c6-01-rm718/bring-up.md has the evidence for every value here
 * (peripheral bases from the public TI OMAP3430 TRM; the firmware image layout is still [I]).
 *
 * Unlike the EKA1 boards, whose SoCs have no public datasheet and were modelled from the phone's
 * own code, the OMAP3430 has a published TRM. This first step is a scaffold in the 9210 idiom:
 *   CPU         Cortex-A8 (OMAP3430), QEMU "cortex-a8"
 *   0x00000000  GPMC CS0 flash window: the core image XIP-mapped there (ROM copy; writes
 *                dropped like NOR) — the first trace read/wrote 0x00..0x28 there, then branched into it [V run]
 *   0x80000000  SDRAM, 256 MB (the OMAP3430 SDRC chip-select 0 base; the C6-01's RAM size [TRM+spec])
 *   0x4806a000  UART3, a real 16550a (mmio, regshift 2): the OMAP3 debug console [TRM]
 *   0x48000000  L4 core/peripheral interconnects (INTCPS 0x48200000, PRCM, GPIO, I2C, McSPI, MMC,
 *                USB, DSS, mailbox): logging stand-ins for now [TRM]
 *   0x6d000000  SDRC (0x6d000000) + GPMC (0x6e000000): logging stand-ins for now [TRM]
 *   everything else: a catch-all that logs ("nokiac6.*: R/W addr size value pc"), keeps written
 *                values, exactly as on the 9210 board, so the next modelled device is chosen from
 *                a firmware trace, not guessed.
 * The interrupt controller (INTCPS) is deliberately only a logger at this stage: modelling it
 * (level/edge, priority, wakeup) is the next step, driven by what the first traces poll.
 *
 * Options: -M nokiac6,rom=FILE[,entry=ADDR]
 *   FILE  a raw EKA2 core image, loaded at the SDRAM base 0x80000000 [I: the exact file the
 *         bootloader hands over, and the entry offset inside it, are to be confirmed from a
 *         real RM-718 image]
 *   ADDR  the reset PC (hex or decimal, default 0x80000000)
 *
 * SPDX-License-Identifier: GPL-2.0-or-later
 */
#include "qemu/osdep.h"
#include "qemu/units.h"
#include "qemu/error-report.h"
#include "qemu/log.h"
#include "qemu/timer.h"
#include "qapi/error.h"
#include "hw/arm/machines-qom.h"
#include "hw/core/boards.h"
#include "hw/core/cpu.h"
#include "hw/core/irq.h"
#include "hw/char/serial.h"
#include "hw/char/serial-mm.h"
#include "system/address-spaces.h"
#include "system/memory.h"
#include "system/reset.h"
#include "system/system.h"
#include "target/arm/cpu.h"

#define C6_FLASH_BASE   0x00000000u   /* GPMC CS0: the core image's XIP window (see init) */
#define C6_XLOAD_BASE   0xEB000000u   /* X-loader descriptor window: tagged list at +0x778 (see init) */
#define C6_SDRAM_BASE   0x80000000u   /* OMAP3430 SDRC CS0 [TRM] */
#define C6_UART3_BASE   0x4806a000u   /* UART3: the debug console [TRM] */
#define C6_INTCPS_BASE  0x48200000u   /* interrupt controller (INTCPS) [TRM] */
#define C6_L4_BASE      0x48000000u
#define C6_L4_SIZE      0x02000000u   /* 0x48000000..0x49ffffff [TRM] */
#define C6_EMIF_BASE    0x6d000000u
#define C6_EMIF_SIZE    0x02000000u   /* SDRC 0x6d000000 + GPMC 0x6e000000 blocks [TRM] */

static char *c6_rom_path;             /* -M nokiac6,rom=FILE */
static uint64_t c6_entry = C6_SDRAM_BASE; /* -M nokiac6,entry=ADDR */
static uint64_t c6_pcsample_ms;     /* -M nokiac6,pcsample=MS: periodic PC sampler (0 = off) */

/* ---- catch-all for unmodelled addresses (the 9210 idiom) ------------------------------------------ */

typedef struct {
    MemoryRegion mr;
    hwaddr base;
    const char *name;
    GHashTable *mem;
    GHashTable *seen;
} C6Unknown;

static uint32_t c6_pc(void)
{
    return current_cpu ? ARM_CPU(current_cpu)->env.regs[15] : 0;
}

static void c6_unknown_log(C6Unknown *u, hwaddr addr, bool wr, uint64_t val, unsigned size)
{
    gpointer k = GUINT_TO_POINTER((guint)(addr & ~3u));
    guint n = GPOINTER_TO_UINT(g_hash_table_lookup(u->seen, k));

    if (n < 16) {
        g_hash_table_insert(u->seen, k, GUINT_TO_POINTER(n + 1));
        qemu_log_mask(LOG_UNIMP, "%s: %s %08" HWADDR_PRIx " %u %08" PRIx64 " pc=%08x%s\n",
                      u->name, wr ? "W" : "R", u->base + addr, size, val, c6_pc(),
                      n + 1 == 16 ? " (further accesses not logged)" : "");
    }
}

static uint64_t c6_unknown_read(void *opaque, hwaddr addr, unsigned size)
{
    C6Unknown *u = opaque;
    uint32_t w = GPOINTER_TO_UINT(g_hash_table_lookup(u->mem, GUINT_TO_POINTER((guint)(addr & ~3u))));
    uint64_t v = (w >> ((addr & 3) * 8)) & (size == 4 ? 0xffffffffu : (1u << (size * 8)) - 1);

    c6_unknown_log(u, addr, false, v, size);
    return v;
}

static void c6_unknown_write(void *opaque, hwaddr addr, uint64_t val, unsigned size)
{
    C6Unknown *u = opaque;
    gpointer k = GUINT_TO_POINTER((guint)(addr & ~3u));
    uint32_t w = GPOINTER_TO_UINT(g_hash_table_lookup(u->mem, k));
    unsigned sh = (addr & 3) * 8;
    uint32_t mask = size == 4 ? 0xffffffffu : ((1u << (size * 8)) - 1) << sh;

    w = (w & ~mask) | (((uint32_t)val << sh) & mask);
    g_hash_table_insert(u->mem, k, GUINT_TO_POINTER(w));
    c6_unknown_log(u, addr, true, val, size);
}

static const MemoryRegionOps c6_unknown_ops = {
    .read = c6_unknown_read,
    .write = c6_unknown_write,
    .endianness = DEVICE_LITTLE_ENDIAN,
    .valid = { .min_access_size = 1, .max_access_size = 4, .unaligned = true },
    .impl = { .min_access_size = 1, .max_access_size = 4 },
};

static void c6_unknown(MemoryRegion *sys, hwaddr base, uint64_t size, const char *name, int prio)
{
    C6Unknown *u = g_new0(C6Unknown, 1);

    u->base = base;
    u->name = name;
    u->mem = g_hash_table_new(g_direct_hash, g_direct_equal);
    u->seen = g_hash_table_new(g_direct_hash, g_direct_equal);
    memory_region_init_io(&u->mr, NULL, &c6_unknown_ops, u, name, size);
    memory_region_add_subregion_overlap(sys, base, &u->mr, prio);
}

/* ---- machine ------------------------------------------------------------------------------------- */

/*
 * Split page at PA 0x2000..0x3000 (priority 3, over flash + ctx overlay):
 * the dc4(9) allocator hands the builder a 0x1000-byte L2 at VA 0x2000,
 * and the builder memsets it — but the same VA page holds the dc4 handler
 * bodies (T[3]/T[5] at 0x204c/0x2064, T[7]/T[8] at 0x24c4/0x24f4) and the
 * dc4 dispatch table ([sl+28] = 0x26c4) that [run 51353773140] immediately
 * reads back (T[10] fetch, PT-install descriptor stores/slot checks). On
 * hardware VA 0x2000 is allocator RAM while the XIP image (table+code) is
 * mapped at a different VA, so both survive; here one VA page must serve
 * both. Reads return ROM bytes for the protected code/table span
 * (offsets 0x04c..0x800, covering T[3]..T[8] entries and table[0..~48])
 * and the RAM buffer elsewhere (buffer pre-seeded with the ROM page, so
 * pre-memset code fetches in the gaps still see ROM bytes); writes to the
 * protected span drop, writes elsewhere land in the buffer (memset,
 * L2 descriptor stores). L2 slots in the writable gaps: offsets
 * 0x000..0x04c (slots 0..0x12) and 0x800..0x1000 (slots 0x200..0x3ff).
 */
typedef struct {
    MemoryRegion mr;
    uint8_t rom[0x1000];
    uint8_t buf[0x1000];
} C6Page2000;

static bool c6_page2000_protected(hwaddr off)
{
    return off >= 0x04c && off < 0x800;
}

static uint64_t c6_page2000_read(void *opaque, hwaddr addr, unsigned size)
{
    C6Page2000 *p = opaque;
    uint64_t v = 0;
    unsigned i;

    for (i = 0; i < size; i++) {
        uint8_t b = c6_page2000_protected(addr + i) ? p->rom[addr + i]
                                                   : p->buf[addr + i];
        v |= (uint64_t)b << (i * 8);
    }
    return v;
}

static void c6_page2000_write(void *opaque, hwaddr addr, uint64_t val,
                              unsigned size)
{
    C6Page2000 *p = opaque;
    unsigned i;
    bool landed = false;
    static int logged;

    for (i = 0; i < size; i++) {
        if (!c6_page2000_protected(addr + i)) {
            p->buf[addr + i] = (uint8_t)(val >> (i * 8));
            landed = true;
        }
    }
    /*
     * Diagnostic [run 51356734941]: boot #1 regressed to the validator
     * after this region landed — some early store into a writable gap
     * (offsets 0x000..0x04c / 0x800..0x1000) changes later behaviour vs
     * the read-only overlay (which dropped it). Log the first landed
     * writes with pc to find the writer; cap keeps the builder memset
     * (1024 word stores) from flooding the log once reached.
     */
    if (landed && logged < 300) {
        logged++;
        qemu_log_mask(LOG_UNIMP, "nokiac6.page2000: W %08" HWADDR_PRIx " %u %08" PRIx64 " pc=%08x\n",
                      0x2000 + addr, size, val, c6_pc());
    }
}

static const MemoryRegionOps c6_page2000_ops = {
    .read = c6_page2000_read,
    .write = c6_page2000_write,
    .endianness = DEVICE_LITTLE_ENDIAN,
    .valid = { .min_access_size = 1, .max_access_size = 4, .unaligned = true },
    .impl = { .min_access_size = 1, .max_access_size = 4 },
};

static void c6_uart_irq(void *opaque, int n, int level)
{
    /* no interrupt controller modelled yet: the UART3 IRQ goes nowhere */
}

static void c6_boot_reset(void *opaque)
{
    ARMCPU *cpu = opaque;

    cpu->env.regs[15] = (uint32_t)c6_entry;
}

/*
 * PC sampler (bring-up evidence only, off by default): a host-clock timer logs the
 * current PC every c6_pcsample_ms milliseconds, so a silent spin (e.g. the stub's
 * panic self-loop, which produces no MMIO traffic for the unmodelled loggers to see)
 * still shows up in the boot trace's top-PC list. The regs[15] read races with the
 * vCPU thread; that is acceptable for a sampler.
 */
static QEMUTimer *c6_pcsample_timer;

static void c6_pcsample_cb(void *opaque)
{
    ARMCPU *cpu = opaque;
    uint32_t pc = cpu ? cpu->env.regs[15] : 0;
    uint32_t lr = cpu ? cpu->env.regs[14] : 0;
    uint32_t sl = cpu ? cpu->env.regs[10] : 0;
    uint32_t sp = cpu ? cpu->env.regs[13] : 0;
    uint32_t r0 = cpu ? cpu->env.regs[0] : 0;
    uint32_t fp = cpu ? cpu->env.regs[11] : 0;

    qemu_log_mask(LOG_UNIMP, "nokiac6.pcsample: R %08x 4 %08x pc=%08x lr=%08x sl=%08x sp=%08x r0=%08x fp=%08x\n",
                  pc, pc, pc, lr, sl, sp, r0, fp);
    timer_mod(c6_pcsample_timer,
              qemu_clock_get_ns(QEMU_CLOCK_HOST) + c6_pcsample_ms * 1000000ULL);
}

static void nokiac6_init(MachineState *machine)
{
    MemoryRegion *sys = get_system_memory();
    g_autofree gchar *rom = NULL;
    gsize len;

    if (!c6_rom_path) {
        error_report("nokiac6: give the core image with -M nokiac6,rom=FILE");
        exit(1);
    }
    if (!g_file_get_contents(c6_rom_path, &rom, &len, NULL)) {
        error_report("nokiac6: cannot read %s", c6_rom_path);
        exit(1);
    }
    if (len == 0 || len > memory_region_size(machine->ram)) {
        error_report("nokiac6: %s (%zu bytes) is empty or larger than the SDRAM", c6_rom_path, len);
        exit(1);
    }
    ARMCPU *cpu = ARM_CPU(cpu_create(machine->cpu_type));

    /* whole-space catch-all first (lowest priority): anything unmodelled logs, as on the 9210 */
    c6_unknown(sys, 0, 0x100000000ULL, "nokiac6.unmodelled", -100);
    /* named logging stand-ins, above the catch-all */
    c6_unknown(sys, C6_L4_BASE, C6_L4_SIZE, "nokiac6.l4", -50);
    c6_unknown(sys, C6_INTCPS_BASE, 0x1000, "nokiac6.intcps", -40);
    c6_unknown(sys, C6_EMIF_BASE, C6_EMIF_SIZE, "nokiac6.emif", -50);

    memory_region_add_subregion(sys, C6_SDRAM_BASE, machine->ram);
    memcpy(memory_region_get_ram_ptr(machine->ram), rom, len);
    /*
     * GPMC chip select 0: on the phone the core image is XIP-mapped at physical 0, and the
     * first trace (RM-718 111.040.1511, workflow run 51121168114) shows the early stub at
     * image+0x1004 reading/writing 0x00..0x28 there before branching into it — with only the
     * catch-all logger there it read zeros and slid through unmapped space forever [V run].
     * Model the window as a ROM copy (image-sized): reads see the image, writes are dropped
     * like NOR flash. (As a writable alias of the SDRAM backing, the stub's writes to 0x00/0x04
     * corrupted the header copy and boot escaped to a Thumb slide at 0xeb000774 [V run
     * 51125660602].)
     *
     * One span must nonetheless be writable: execution runs XIP at VA 0 in the traces
     * (ip = 0), so the context struct the tag walk derives (sl = ip+0x19e4, asserted by the
     * dc4(9) check at image+0x4a8) sits at VA 0x19e4 inside this window. A fully writable
     * window breaks the entry stub instead: its pair-compaction writes at VA 0x00..0x28 then
     * persist in the copy being executed and boot diverges before the vector stamp into a
     * Thumb slide at 0xEB010000 [V run 51152985686]. So overlay RAM over VA 0x1000..0x4000
     * (the context span sl..sl+0x2000), initialized from the image bytes there, above the
     * ROM: header/vector writes stay dropped, context writes persist. (Later superseded:
     * with sl properly mirror-based, context writes never land in this span, and its
     * writability let the builder's L2 memset at VA 0x2000 zero the dc4 table — the
     * overlay is read-only now, see the ctx creation below.)
     */
    MemoryRegion *flash = g_new(MemoryRegion, 1);
    memory_region_init_rom(flash, NULL, "nokiac6.flash", len, &error_fatal);
    memcpy(memory_region_get_ram_ptr(flash), rom, len);
    memory_region_set_readonly(flash, true);
    memory_region_add_subregion(sys, C6_FLASH_BASE, flash);
    MemoryRegion *ctx = g_new(MemoryRegion, 1);
    memory_region_init_rom(ctx, NULL, "nokiac6.context", 0x3000, &error_fatal);
    memcpy(memory_region_get_ram_ptr(ctx), rom + 0x1000, 0x3000);
    /*
     * Read-only like the flash: this span holds the XIP image bytes at
     * VA 0x1000..0x4000. It was writable RAM so context writes would
     * persist, but context accesses actually go through the mirror span
     * (sl = 0x2fd019e4) — the only writes landing here are the builder's
     * L2-table memset at VA 0x2000 (H3's allocator return), which zeroed
     * the dc4 dispatch table at 0x26c4 and sent the idx10 pop to VA 0
     * [run 51350198927]. On hardware those writes hit read-only XIP flash
     * and are dropped. (Init-time seeds above/below use the RAM pointer
     * directly, so they still land.)
     */
    memory_region_set_readonly(ctx, true);
    memory_region_add_subregion_overlap(sys, 0x1000, ctx, 1);
    /*
     * Mirror of the context span at VA 0x2fd01000..0x2fd04000: on hardware the
     * image also exists as a writable copy and the context struct lives there
     * — setup B (0x1cd8, called from setup A) re-derives
     * sl = [tag4+8] + [tag4+12] - 0x300000 = 0x2fd019e4, after which every
     * [sl+..] access (including the 0x1d64 tag-list copy dest sl+0x1088 and
     * the entry path's sl+0x1800 memset) lands in this mirror, preloaded with
     * the image words. Under the old VA-0-only overlay (tag4 split 0/0x3019e4)
     * the copy overwrote XIP code at 0x2a6c..0x2ab4 — including 0x27f0's
     * finish pop at 0x2aa0 — and boot slid through the copied tag bytes into
     * the panic spin [run 51184786030: fetches at 0x2a94 read tag words].
     * The VA-0 overlay above stays for the early stub phase (sl = ip+0x19e4
     * with ip = 0, the dc4(9) assert).
     */
    MemoryRegion *ctxhi = g_new(MemoryRegion, 1);
    memory_region_init_ram(ctxhi, NULL, "nokiac6.context-hi", 0x3000, &error_fatal);
    memcpy(memory_region_get_ram_ptr(ctxhi), rom + 0x1000, 0x3000);
    memory_region_add_subregion_overlap(sys, 0x2fd01000, ctxhi, 1);
    /*
     * X-loader region template: the entry path's mega-function (image+0x390)
     * copies quads {va_base, size, ?, pa_base} from the template pointer
     * dc4(3) returns into the [sl+24] table the PA<->VA translators
     * (0x1030/0x1070) walk. In the extracted image the template at
     * image+0x2054 is all zeros (the X-loader fills it in the RAM copy on
     * hardware), so the table stays empty and the 0x10b0 validator panics in
     * 0x1070 on the first translation [run 51187062739]. Seed one
     * identity-mapped SDRAM region {0x80000000, 0x10000000, 0, 0x80000000}
     * plus a zero terminator — but at overlay VA 0x2e00, not image+0x2054:
     * the terminator quad at 0x2064 would clobber dc4 T[5], and T[5]
     * returns pc-relative table pointers (image+0x2094/0x2108) so it cannot
     * itself be relocated [run 51196694531]. dc4 T[3] (`add r0,pc,#0` at
     * image+0x204c) is patched in the overlay to `mov r0,#0x2e00` so the
     * copy loop reads the seeded template.
     */
    {
        uint32_t *ctxp = (uint32_t *)memory_region_get_ram_ptr(ctx);
        uint32_t *ctxhip = (uint32_t *)memory_region_get_ram_ptr(ctxhi);

        ctxp[0x104c / 4] = 0xe3a00c2eu; /* dc4 T[3]: mov r0,#0x2e00 (template) */
        ctxp[0x1e00 / 4] = 0x80000000u;
        ctxp[0x1e04 / 4] = 0x10000000u;
        ctxp[0x1e08 / 4] = 0;
        ctxp[0x1e0c / 4] = 0x80000000u;
        ctxp[0x1e10 / 4] = 0;
        ctxp[0x1e14 / 4] = 0;
        ctxp[0x1e18 / 4] = 0;
        ctxp[0x1e1c / 4] = 0;
        /*
         * The mega-function's tail jump (image+0x940) is `ldr lr,[fp,#16];
         * mov pc,lr` with fp = [sl+20] reloaded before the relocator at
         * 0x46c and never reloaded after it, so it reads the slot-2 address
         * word through the *pre-relocation* VA (the mirror span). Hardware
         * has a real code VA in that slot from a third X-loader tag-4 pair;
         * our one tag-4 node leaves the image word 0x11000 (data) there,
         * jumping into the structured table. Point it at the XIP
         * next-phase entry 0x980 (identity section 0) [run 51195626909].
         * NB: the tracer window below (priority 2) shadows this mirror for
         * reads, so the same word is patched in its backing store too —
         * patching only here had no effect [run 51196694531].
         */
        ctxhip[0x22f4 / 4] = 0x00000980u;
    }
    /*
     * Traced window over the mirror span at priority 2: every post-rebase
     * context-RAM access logs (fetches stay on the silent ROM). Started as
     * the pair-table span 0x31e0..0x3300 (run 51179419948: never touched),
     * widened to the whole span so the entry path's [sl+..] stores and its
     * sl+0x1800 memset show their last access whatever the divergence is.
     * Preloaded with the image words the mirror would have initialized the
     * span with, so reads/writes behave as the mirror's did.
     */
    {
        C6Unknown *tr = g_new0(C6Unknown, 1);
        hwaddr a;

        tr->base = 0x2fd01000;
        tr->name = "nokiac6.trace";
        tr->mem = g_hash_table_new(g_direct_hash, g_direct_equal);
        tr->seen = g_hash_table_new(g_direct_hash, g_direct_equal);
        for (a = 0x1000; a < 0x4000; a += 4) {
            uint32_t w;

            memcpy(&w, rom + a, 4);
            g_hash_table_insert(tr->mem, GUINT_TO_POINTER((guint)(a - 0x1000)),
                                GUINT_TO_POINTER(w));
        }
        /*
         * Same [fp+16] tail-jump slot as the mirror patch above (offset
         * 0x22f4): this tracer at priority 2 shadows the mirror, so reads
         * of VA 0x2fd032f4 return the preloaded image word 0x11000, not the
         * ctxhi patch — which is why PR #54 changed nothing [run
         * 51196694531]. Patch the backing store too.
         */
        g_hash_table_insert(tr->mem, GUINT_TO_POINTER((guint)0x22f4),
                            GUINT_TO_POINTER((guint)0x00000980u));
        memory_region_init_io(&tr->mr, NULL, &c6_unknown_ops, tr, "nokiac6.trace", 0x3000);
        memory_region_add_subregion_overlap(sys, 0x2fd01000, &tr->mr, 2);
    }
    /*
     * (A traced window over the dc4 table at PA 0x26c0..0x2710 briefly
     * lived here to log entry loads at image+0xdd0; it exposed the
     * table-zeroing memset above and was removed — with the overlay
     * read-only, entry loads read the ROM values silently again.)
     */
    /*
     * Relocated code/context window at VA 0xF0000000: the relocator (0x1718)
     * copies the image+context here, fixes up pointers (walker at 0x1a94),
     * and jumps in with sl=0xF0000000+0x19e4, then installs TTBR via dc4(13).
     * Until the copy lands, fetches at 0xF0000000 must not read zeros (that
     * faulted boot #1 back to the stub into a garbage warm re-entry
     * [run 51188360541]), so preload the window with the image head; the
     * firmware's own copy/fixups overwrite it as they run.
     */
    MemoryRegion *reloc = g_new(MemoryRegion, 1);
    memory_region_init_ram(reloc, NULL, "nokiac6.reloc", 0x10000, &error_fatal);
    memcpy(memory_region_get_ram_ptr(reloc), rom, 0x10000);
    memory_region_add_subregion_overlap(sys, 0xF0000000, reloc, 1);
    /*
     * Low-VA allocation RAM at VA 0x4000..0x20000 (priority 2 over the
     * flash): the dc4(9) dispatch allocator (0x18e8) hands out low VAs —
     * the builder's L1 at 0x4000 (0x4000 bytes), PT pages after it. On
     * hardware those VAs are RAM (the XIP image lives at a different VA);
     * in this model PA 0x4000+ is the read-only flash, so the L1 memset
     * and descriptor stores were dropped and the occupied-slot check at
     * image+0x1598 misfired on ROM words [run 51352588950]. The L2
     * allocation at 0x2000 is the split nokiac6.page2000 region below
     * (its span also holds the dc4 table + handler bodies, so plain RAM
     * there would let the builder memset zero them).
     */
    MemoryRegion *lowram = g_new(MemoryRegion, 1);
    memory_region_init_ram(lowram, NULL, "nokiac6.lowram", 0x1c000, &error_fatal);
    memory_region_add_subregion_overlap(sys, 0x4000, lowram, 2);
    /*
     * Split page at VA 0x2000..0x3000 (priority 3): the allocator's L2
     * allocation lands here, but so do the dc4 handler bodies and the
     * dispatch table the boot reads right after the L2 memset — see
     * C6Page2000 above. [run 51353773140] boot #2 panicked at the
     * PT-install occupied-slot check (image+0x149c) reading ROM words
     * from L2 slots in this page.
     */
    {
        C6Page2000 *p2 = g_new(C6Page2000, 1);

        memcpy(p2->rom, rom + 0x2000, 0x1000);
        memcpy(p2->buf, rom + 0x2000, 0x1000);
        memory_region_init_io(&p2->mr, NULL, &c6_page2000_ops, p2,
                              "nokiac6.page2000", 0x1000);
        memory_region_add_subregion_overlap(sys, 0x2000, &p2->mr, 3);
    }
    /*
     * X-loader descriptor window: before the stub enables its own MMU, setup code at
     * image+0x1b0c walks a tagged linked list at VA 0xEB000778 (walk at 0x1dbc; head is the
     * stamped image word 2) with the MMU still off, so VA = PA here. On the phone the
     * X-loader builds this list and maps it at 0xEB000000; it is not verbatim in the core
     * image (five CI scans of core.bin found no plausible head), so synthesize the minimal
     * chain the walk consumes [V disasm/run 51149067722]. Node layout {tag, next-offset,
     * [+8], [+12]}; advance by [+4], tag 2 ends the list (returns NULL):
     *   tag 4 (helper 0x1cd8): sl = [n+12] + [n+8] - 0x300000 must equal ip+0x19e4 (the
     *     dc4(9) assert at image+0x4a8). Split as the hardware values imply [I]:
     *     [n+8] = 0x30000000 (the writable SDRAM copy of the image the context
     *     struct lives in), [n+12] = 0x19e4 (its offset) — an earlier split
     *     (0 / 0x3019e4) put sl=0x19e4 in the XIP window, where the 0x1d64
     *     list copy clobbered code at sl+0x1088 [run 51184786030].
     *   tags 22/13 (setup A): [n+8] is stored to context fields; no consumer sliced
     *     yet, so keep 0 [I].
     *   tag 10: [n+8] points at a 32-byte descriptor array in this window (0xEB000800)
     *     that function 0x27f0 iterates: [+0]/[+4] feed a region end-pointer, the byte
     *     at +20 is 0xFF for the terminator entry, else a 12-byte signature ("UPDAPP"/
     *     "DSP0" accepted, "RAP3" skipped) selecting the region size [run 51173223067].
     *     Terminator-only entry for now [I]; real regions may be needed downstream.
     *   Terminator [+4] = 4, not 0: the 0x1d64 copy helper copies [n+4] bytes starting
     *     at the tag word and stops only when the count reaches exactly 0; a 0 count
     *     overruns the list into zero RAM until the 0x300-word guard panics [run
     *     51157951991: spin PC 0x1ad8 right after setup A].
     */
    MemoryRegion *xload = g_new(MemoryRegion, 1);
    memory_region_init_ram(xload, NULL, "nokiac6.xloader", 0x10000, &error_fatal);
    memory_region_add_subregion_overlap(sys, C6_XLOAD_BASE, xload, -60);
    {
        uint32_t *p = (uint32_t *)memory_region_get_ram_ptr(xload);
        static const uint32_t nodes[][4] = {
            { 4,  0x10, 0x30000000u, 0x000019e4u },
            { 22, 0x10, 0, 0 },
            { 13, 0x10, 0, 0 },
            { 10, 0x10, 0xeb000800u, 0 },
            { 2,  4,    0, 0 },
        };

        memset(p, 0, 0x10000);
        memcpy(&p[0x778 / 4], nodes, sizeof(nodes));
        ((uint8_t *)p)[0x800 + 20] = 0xff; /* tag-10 descriptor terminator (see above) */
    }
    /* after the CPU's own reset handler (registered by cpu_create above): start at the entry */
    qemu_register_reset(c6_boot_reset, cpu);

    /* UART3 at 0x4806a000: a real 16550a, so firmware printk has somewhere to go.
     * Its IRQ is unconnected until the INTCPS is modelled. */
    serial_mm_init(sys, C6_UART3_BASE, 2, qemu_allocate_irq(c6_uart_irq, NULL, 1),
                   115200, serial_hd(0), DEVICE_LITTLE_ENDIAN);

    if (c6_pcsample_ms) {
        c6_pcsample_timer = timer_new_ns(QEMU_CLOCK_HOST, c6_pcsample_cb, cpu);
        timer_mod(c6_pcsample_timer,
                  qemu_clock_get_ns(QEMU_CLOCK_HOST) + c6_pcsample_ms * 1000000ULL);
    }
}

static char *c6_get_rom(Object *obj, Error **errp)
{
    return g_strdup(c6_rom_path ? c6_rom_path : "");
}

static void c6_set_rom(Object *obj, const char *value, Error **errp)
{
    g_free(c6_rom_path);
    c6_rom_path = *value ? g_strdup(value) : NULL;
}

static char *c6_get_entry(Object *obj, Error **errp)
{
    return g_strdup_printf("0x%" PRIx64, c6_entry);
}

static void c6_set_entry(Object *obj, const char *value, Error **errp)
{
    c6_entry = strtoull(value, NULL, 0);
}

static char *c6_get_pcsample(Object *obj, Error **errp)
{
    return g_strdup_printf("%" PRIu64, c6_pcsample_ms);
}

static void c6_set_pcsample(Object *obj, const char *value, Error **errp)
{
    c6_pcsample_ms = strtoull(value, NULL, 0);
}

static void nokiac6_class_init(ObjectClass *oc, const void *data)
{
    MachineClass *mc = MACHINE_CLASS(oc);

    object_class_property_add_str(oc, "rom", c6_get_rom, c6_set_rom);
    object_class_property_set_description(oc, "rom", "raw EKA2 core image, loaded at the SDRAM base 0x80000000");
    object_class_property_add_str(oc, "entry", c6_get_entry, c6_set_entry);
    object_class_property_set_description(oc, "entry", "reset PC (hex), default 0x80000000");
    object_class_property_add_str(oc, "pcsample", c6_get_pcsample, c6_set_pcsample);
    object_class_property_set_description(oc, "pcsample", "log PC every N ms (host clock, 0=off)");
    mc->desc = "Nokia C6-01 (RM-718, TI OMAP3430 Cortex-A8, Symbian^3 EKA2) bring-up board";
    mc->init = nokiac6_init;
    mc->ignore_memory_transaction_failures = true;
    mc->default_cpu_type = ARM_CPU_TYPE_NAME("cortex-a8");
    mc->default_ram_size = 256 * MiB;
    mc->default_ram_id = "nokiac6.sdram";
}

static const TypeInfo nokiac6_type = {
    .name = MACHINE_TYPE_NAME("nokiac6"),
    .parent = TYPE_MACHINE,
    .class_init = nokiac6_class_init,
    .interfaces = arm_machine_interfaces,
};

static void nokiac6_register(void)
{
    type_register_static(&nokiac6_type);
}

type_init(nokiac6_register)
