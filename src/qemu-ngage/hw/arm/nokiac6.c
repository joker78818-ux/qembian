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
#define C6_SDRAM_BASE   0x80000000u   /* OMAP3430 SDRC CS0 [TRM] */
#define C6_UART3_BASE   0x4806a000u   /* UART3: the debug console [TRM] */
#define C6_INTCPS_BASE  0x48200000u   /* interrupt controller (INTCPS) [TRM] */
#define C6_L4_BASE      0x48000000u
#define C6_L4_SIZE      0x02000000u   /* 0x48000000..0x49ffffff [TRM] */
#define C6_EMIF_BASE    0x6d000000u
#define C6_EMIF_SIZE    0x02000000u   /* SDRC 0x6d000000 + GPMC 0x6e000000 blocks [TRM] */

static char *c6_rom_path;             /* -M nokiac6,rom=FILE */
static uint64_t c6_entry = C6_SDRAM_BASE; /* -M nokiac6,entry=ADDR */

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

static void c6_uart_irq(void *opaque, int n, int level)
{
    /* no interrupt controller modelled yet: the UART3 IRQ goes nowhere */
}

static void c6_boot_reset(void *opaque)
{
    ARMCPU *cpu = opaque;

    cpu->env.regs[15] = (uint32_t)c6_entry;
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
     * 51125660602] — evidence the window must not be writable RAM.)
     */
    MemoryRegion *flash = g_new(MemoryRegion, 1);
    memory_region_init_rom(flash, NULL, "nokiac6.flash", len, &error_fatal);
    memcpy(memory_region_get_ram_ptr(flash), rom, len);
    memory_region_set_readonly(flash, true);
    memory_region_add_subregion(sys, C6_FLASH_BASE, flash);
    /* after the CPU's own reset handler (registered by cpu_create above): start at the entry */
    qemu_register_reset(c6_boot_reset, cpu);

    /* UART3 at 0x4806a000: a real 16550a, so firmware printk has somewhere to go.
     * Its IRQ is unconnected until the INTCPS is modelled. */
    serial_mm_init(sys, C6_UART3_BASE, 2, qemu_allocate_irq(c6_uart_irq, NULL, 1),
                   115200, serial_hd(0), DEVICE_LITTLE_ENDIAN);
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

static void nokiac6_class_init(ObjectClass *oc, const void *data)
{
    MachineClass *mc = MACHINE_CLASS(oc);

    object_class_property_add_str(oc, "rom", c6_get_rom, c6_set_rom);
    object_class_property_set_description(oc, "rom", "raw EKA2 core image, loaded at the SDRAM base 0x80000000");
    object_class_property_add_str(oc, "entry", c6_get_entry, c6_set_entry);
    object_class_property_set_description(oc, "entry", "reset PC (hex), default 0x80000000");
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
