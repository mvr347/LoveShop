package dev.lovelace.loveshops.gui;

import static org.junit.jupiter.api.Assertions.*;

import dev.lovelace.lovecore.api.economy.*;
import dev.lovelace.loveshops.LoveShops;
import java.util.*;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.*;
import org.bukkit.inventory.*;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.*;
import org.mockbukkit.mockbukkit.*;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

/** The banker's risky deposit: invest from the coin table, limits, payout order and the menu layout (gui_gen, 36 slots). */
class BankerDepositTest {
  ServerMock server; LoveShops plugin; PlayerMock player; Coins coins;

  static class Coins implements LoveEconomy {
    long given; int calls; boolean fits = true;
    public String currencyName(){return "монеты";}
    public List<Denomination> denominations(){return List.of(new Denomination("copper_coin",1));}
    public long balance(Player p){return given;}
    public boolean has(Player p,long n){return true;}
    public boolean charge(Player p,long n){return false;}
    public void give(Player p,long n){given+=n;calls++;}
    public boolean canFit(Player p,long n){return fits;}
    public long valueOf(ItemStack stack){return stack.getType()==Material.IRON_NUGGET?1:0;}
  }

  @BeforeEach void setup(){
    server=MockBukkit.mock();server.addSimpleWorld("world");
    var core=MockBukkit.createMockPlugin("LoveCore");MockBukkit.createMockPlugin("LoveEssential");
    coins=new Coins();server.getServicesManager().register(LoveEconomy.class,coins,core,ServicePriority.Normal);
    plugin=MockBukkit.load(LoveShops.class);player=server.addPlayer();
    waitFor(() -> plugin.getBankerManager().depositsReady());
  }
  @AfterEach void close(){MockBukkit.unmock();}

  void waitFor(java.util.function.BooleanSupplier ok){
    for(int i=0;i<300 && !ok.getAsBoolean();i++){
      server.getScheduler().performTicks(1);
      try{Thread.sleep(10);}catch(InterruptedException e){Thread.currentThread().interrupt();}
    }
    assertTrue(ok.getAsBoolean(),"condition not reached in time");
  }
  void click(int slot){
    server.getPluginManager().callEvent(new InventoryClickEvent(player.getOpenInventory(),
        InventoryType.SlotType.CONTAINER,slot,ClickType.LEFT,InventoryAction.PICKUP_ALL));
    server.getScheduler().performTicks(2);
  }
  void putOnTable(int amount){
    player.setItemOnCursor(new ItemStack(Material.IRON_NUGGET,amount));
    server.getPluginManager().callEvent(new InventoryClickEvent(player.getOpenInventory(),
        InventoryType.SlotType.CONTAINER,BankerGui.tableSlot(player),ClickType.LEFT,InventoryAction.SWAP_WITH_CURSOR));
    server.getScheduler().performTicks(2);
  }
  void openOnDepositTab(int onTable){
    new BankerGui(plugin,player).open();
    putOnTable(onTable);
    click(BankerGui.SLOT_TAB_DEPOSIT);
  }

  @Test void investTakesTheTableMinusFeeAndWithdrawPaysItBack(){
    openOnDepositTab(1000);
    assertEquals(BankerGui.Tab.DEPOSIT,BankerGui.tab(player));
    click(BankerGui.SLOT_INVEST);
    var d=plugin.getBankerManager().deposit(player.getUniqueId());
    assertNotNull(d);
    assertEquals(930,d.principal());   // 7% fee of 1000 = 70, rounded up
    assertEquals(930,d.balance());
    player.closeInventory();
    assertEquals(0,coins.given,"the table was invested, so nothing is refunded on close");

    new BankerGui(plugin,player).open();
    click(BankerGui.SLOT_TAB_DEPOSIT);
    click(BankerGui.SLOT_WITHDRAW);
    waitFor(() -> coins.given==930);
    assertNull(plugin.getBankerManager().deposit(player.getUniqueId()));
    assertEquals(1,coins.calls);
  }

  @Test void overTheLimitKeepsTheCoinsOnTheTable(){
    openOnDepositTab(30000);
    click(BankerGui.SLOT_INVEST);
    assertNull(plugin.getBankerManager().deposit(player.getUniqueId()));
    player.closeInventory();
    assertEquals(30000,coins.given);
  }

  @Test void belowTheMinimumIsRejected(){
    openOnDepositTab(50);
    click(BankerGui.SLOT_INVEST);
    assertNull(plugin.getBankerManager().deposit(player.getUniqueId()));
  }

  @Test void withdrawWithoutRoomChangesNothing(){
    openOnDepositTab(1000);
    click(BankerGui.SLOT_INVEST);
    coins.fits=false;
    click(BankerGui.SLOT_WITHDRAW);
    server.getScheduler().performTicks(5);
    assertNotNull(plugin.getBankerManager().deposit(player.getUniqueId()));
    assertEquals(0,coins.given);
  }

  @Test void secondInvestStacksUpToTheLimit(){
    openOnDepositTab(1000);
    click(BankerGui.SLOT_INVEST);
    putOnTable(1000);
    click(BankerGui.SLOT_INVEST);
    assertEquals(1860,plugin.getBankerManager().deposit(player.getUniqueId()).principal());
  }

  @Test void dueStepsAreSettledOnceAndNotRerolledByReopening(){
    openOnDepositTab(1000);
    click(BankerGui.SLOT_INVEST);
    var mgr=plugin.getBankerManager();
    long later=System.currentTimeMillis()/1000L+43_200L*3+10;
    var first=mgr.settle(player.getUniqueId(),later);
    var again=mgr.settle(player.getUniqueId(),later);
    assertEquals(first,again,"a second look at the same moment must not play more steps");
    assertTrue(first.lastStepAt()>mgr.deposit(player.getUniqueId()).openedAt());
  }

  @Test void layoutFollowsGuiGenOnBothTabs(){
    new BankerGui(plugin,player).open();
    putOnTable(500);
    for(BankerGui.Tab tab:BankerGui.Tab.values()){
      click(tab==BankerGui.Tab.EXCHANGE?BankerGui.SLOT_TAB_EXCHANGE:BankerGui.SLOT_TAB_DEPOSIT);
      Inventory inv=player.getOpenInventory().getTopInventory();
      assertEquals(36,inv.getSize());
      // Header (0-8) and Footer (27-35) never hold air.
      for(int i=0;i<9;i++) assertNotNull(inv.getItem(i),tab+" header "+i);
      for(int i=27;i<36;i++) assertNotNull(inv.getItem(i),tab+" footer "+i);
      // Control buttons only on 3 and 5 of the Header: the rest of 1-8 is glass.
      for(int i:new int[]{1,2,4,6,7,8}) assertEquals(Material.GRAY_STAINED_GLASS_PANE,inv.getItem(i).getType(),tab+" header glass "+i);
      // Footer: glass on 27-34, Close on the last slot.
      for(int i=27;i<35;i++) assertEquals(Material.GRAY_STAINED_GLASS_PANE,inv.getItem(i).getType(),tab+" footer glass "+i);
      assertEquals(Material.PLAYER_HEAD,inv.getItem(BankerGui.SLOT_CLOSE).getType());
      // Work zone 9-26: no glass anywhere, side walls empty.
      for(int i=9;i<27;i++){
        var it=inv.getItem(i);
        if(it!=null) assertNotEquals(Material.GRAY_STAINED_GLASS_PANE,it.getType(),tab+" glass in work zone "+i);
      }
      for(int i:new int[]{9,17,18,26}) assertNull(inv.getItem(i),tab+" side wall "+i);
    }
  }

  @Test void depositTabCentersItsFourItemsAndTableMovesWithTheTab(){
    new BankerGui(plugin,player).open();
    click(BankerGui.SLOT_TAB_DEPOSIT);
    Inventory inv=player.getOpenInventory().getTopInventory();
    for(int i:new int[]{10,12,14,16}) assertNotNull(inv.getItem(i),"slot "+i);
    for(int i:new int[]{11,13,15,19,20,21,22,23,24,25}) assertNull(inv.getItem(i),"slot "+i);
    putOnTable(700);   // the table lives on slot 10 on this tab
    click(BankerGui.SLOT_INVEST);
    assertEquals(651,plugin.getBankerManager().deposit(player.getUniqueId()).principal());
    click(BankerGui.SLOT_TAB_EXCHANGE);
    inv=player.getOpenInventory().getTopInventory();
    assertNull(inv.getItem(BankerGui.SLOT_INVEST),"nothing of the deposit tab is left on the exchange tab");
    assertNotNull(inv.getItem(BankerGui.SLOT_DEPOSIT));
  }

  @Test void switchingDepositsOffNeverTrapsAnExistingDeposit(){
    openOnDepositTab(1000);
    click(BankerGui.SLOT_INVEST);
    player.closeInventory();
    plugin.getConfig().set("banker.deposit.enabled",false);
    new BankerGui(plugin,player).open();
    click(BankerGui.SLOT_TAB_DEPOSIT);
    assertEquals(BankerGui.Tab.DEPOSIT,BankerGui.tab(player),"the tab stays for a player who has a deposit");
    putOnTable(500);
    click(BankerGui.SLOT_INVEST);
    assertEquals(930,plugin.getBankerManager().deposit(player.getUniqueId()).principal(),"no new money goes in");
    click(BankerGui.SLOT_WITHDRAW);
    waitFor(() -> coins.given>=930);
  }

  @Test void noInvestWhileAPayoutIsInFlight(){
    openOnDepositTab(1000);
    click(BankerGui.SLOT_INVEST);
    coins.fits=true;
    // Called directly, with no tick performed afterwards: the payout task cannot have run yet.
    assertEquals(dev.lovelace.loveshops.managers.BankerManager.WithdrawStatus.OK,
        plugin.getBankerManager().withdraw(player,coins,System.currentTimeMillis()/1000L));
    // The record is gone but the coins are not given yet: a new deposit now could be overwritten by a restore.
    var r=plugin.getBankerManager().invest(player.getUniqueId(),1000,System.currentTimeMillis()/1000L);
    assertEquals(dev.lovelace.loveshops.managers.BankerManager.InvestStatus.NOT_READY,r.status());
    waitFor(() -> coins.given==930);
    var after=plugin.getBankerManager().invest(player.getUniqueId(),1000,System.currentTimeMillis()/1000L);
    assertEquals(dev.lovelace.loveshops.managers.BankerManager.InvestStatus.OK,after.status());
  }
}
