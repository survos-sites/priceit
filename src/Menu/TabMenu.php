<?php

declare(strict_types=1);

namespace App\Menu;

use Survos\FwBundle\Event\KnpMenuEvent;
use App\Service\CollectionSites;
use Symfony\Component\HttpFoundation\RequestStack;
use Survos\FwBundle\Menu\KnpMenuHelperInterface;
use Survos\FwBundle\Menu\KnpMenuHelperTrait;
use Symfony\Component\EventDispatcher\Attribute\AsEventListener;

/**
 * The bottom tab bar.
 *
 * MOBILE_TAB_MENU_LINKED, not MOBILE_TAB_MENU: the latter renders href="#tab-{name}" anchors
 * into a client-side tab set held in one document, and every screen here is its own Symfony
 * route rendered on the server -- which is also why f7_controller disables F7's router.
 *
 * This replaces a hardcoded tab array in base.html.twig. The array worked, but its active
 * state was hand-rolled, down to an active_for list so an item detail page kept "Items" lit.
 * KnpMenu's matcher already answers that from the route.
 */
final class TabMenu implements KnpMenuHelperInterface
{
    use KnpMenuHelperTrait;

    public function __construct(private CollectionSites $sites, private RequestStack $requests) {}

    #[AsEventListener(event: KnpMenuEvent::MOBILE_TAB_MENU_LINKED)]
    public function tabMenu(KnpMenuEvent $event): void
    {
        $menu = $event->getMenu();
        $request = $this->requests->getCurrentRequest();
        $profile = $request ? $this->sites->profileFor($request) : null;
        if ($profile !== null) {
            $this->add($menu, uri: $this->sites->appPath($profile), label: CollectionSites::PROFILES[$profile]['name'], icon: 'tabler:camera');
            $this->add($menu, route: 'app_login', label: 'Account', icon: 'tabler:user');
            return;
        }

        $this->add($menu, route: 'app_profiles', label: 'Profiles', icon: 'tabler:camera');
        $collections = $this->add($menu, route: 'inventory_index', label: 'Collections', icon: 'tabler:archive', returnItem: true);
        $collections->setExtra('routes', ['inventory_index', 'inventory_review']);

        // First, because it is what most volunteers came for: what is it, what do we charge.
        $this->add($menu, route: 'app_lookup', label: 'Price it', icon: 'tabler:search');


        $items = $this->add($menu, route: 'app_item_index', label: 'Items', icon: 'tabler:list', returnItem: true);

        // Dropping into an item is still being in Items, and KnpMenu's RouteVoter matches the
        // exact route only -- so without this the tabbar goes blank on a detail page, which
        // reads as having left the app. The voter reads this extra as a list
        // (Knp\Menu\Matcher\Voter\RouteVoter), and add() supports 'routes' internally but does
        // not expose it as an argument.
        $items->setExtra('routes', ['app_item_index', 'app_item_show']);
    }
}
