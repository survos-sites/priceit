<?php

declare(strict_types=1);

namespace App\EventSubscriber;

use App\Service\CollectionSites;
use App\Profile\CaptureProfile;
use Symfony\Component\EventDispatcher\Attribute\AsEventListener;
use Symfony\Component\HttpFoundation\JsonResponse;
use Symfony\Component\HttpFoundation\RedirectResponse;
use Symfony\Component\HttpKernel\Event\RequestEvent;
use Symfony\Component\HttpKernel\KernelEvents;
use Symfony\Component\Security\Http\Event\LoginSuccessEvent;

/** Keep legacy URLs and stale saved login targets inside the hostname's collection. */
final readonly class CollectionContextSubscriber
{
    public function __construct(private CollectionSites $sites) {}

    #[AsEventListener(event: KernelEvents::REQUEST, priority: 16)]
    public function onRequest(RequestEvent $event): void
    {
        if (!$event->isMainRequest()) return;
        $request = $event->getRequest();
        $profile = $this->sites->profileFor($request);
        if ($profile === null) return;
        $request->attributes->set('_collection_profile', $profile);
        $request->attributes->set('_collection_name', CollectionSites::PROFILES[$profile]['name']);
        $path = $request->getPathInfo();
        if (!$request->isMethodSafe() && in_array($path, ['/api/camera/capture', '/inventory/capture'], true) && in_array($profile, ['medical', 'garage-sale', 'resale'], true)) {
            $request->request->set('profile', match ($profile) {
                'medical' => CaptureProfile::MedicalEquipment->value,
                'resale' => CaptureProfile::Resale->value,
                default => CaptureProfile::GarageSale->value,
            });
        }
        $routeProfile = $request->attributes->get('profile');
        $wrongProfile = is_string($routeProfile) && $routeProfile !== $profile;
        $legacyCapture = in_array($path, ['/capture', '/inventory/capture', '/books/capture', '/stones/capture'], true);
        $pricing = in_array($profile, ['stone', 'book'], true) && preg_match('#^/(lookup|inventory|items|admin)(/|$)#', $path);
        if ($request->isMethod('GET') && ($wrongProfile || $legacyCapture || $pricing || ($path === '/app' && !$routeProfile))) {
            $event->setResponse(new RedirectResponse($this->sites->appPath($profile)));
            return;
        }
        // Stop old cached forms from submitting a pricing capture under a stone/book host.
        $wrongUpload = in_array($profile, ['stone', 'book'], true) && preg_match('#^/(api/(camera|items|media)|lookup|inventory)(/|$)#', $path);
        $stoneUploadElsewhere = $profile !== 'stone' && preg_match('#^/(api/)?stones(/|$)#', $path);
        if (!$request->isMethodSafe() && ($wrongProfile || $wrongUpload || $stoneUploadElsewhere)) {
            $event->setResponse(new JsonResponse(['error' => 'This action belongs to a different collection. Reopen this site’s capture page.'], 409));
        }
    }
    #[AsEventListener(event: LoginSuccessEvent::class)]
    public function onLogin(LoginSuccessEvent $event): void
    {
        if ($event->getFirewallName() !== 'main') return;
        $request = $event->getRequest();
        $profile = $this->sites->profileFor($request);
        if ($profile === null) return;
        $target = $event->getResponse()?->headers->get('Location', '') ?? '';
        $origin = $request->getSchemeAndHttpHost();
        $path = str_starts_with($target, $origin.'/') ? substr($target, strlen($origin)) : $target;
        $targetPath = parse_url($path, PHP_URL_PATH);
        $allowed = [$this->sites->appPath($profile), '/app'];
        if ($profile === 'stone') $allowed[] = '/stones/pair';
        if (!str_starts_with($path, '/') || str_starts_with($path, '//') || !in_array($targetPath, $allowed, true)) {
            $event->setResponse(new RedirectResponse($this->sites->appPath($profile)));
        }
    }

}
