<?php

declare(strict_types=1);

namespace App\Controller;

use App\Entity\User;
use App\Security\StoneAppToken;
use App\Service\StoneCaptureUpload;
use Symfony\Bundle\FrameworkBundle\Controller\AbstractController;
use Symfony\Component\HttpFoundation\File\UploadedFile;
use Symfony\Component\HttpFoundation\JsonResponse;
use Symfony\Component\HttpFoundation\Request;
use Symfony\Component\HttpFoundation\Response;
use Symfony\Component\Routing\Attribute\Route;
use Symfony\Component\Security\Http\Attribute\IsGranted;

/**
 * The native Android "Stone Camera" app (android/ in this repo).
 *
 * Pairing: open /stones/pair in the phone's browser while signed in and tap the button;
 * the stonecam:// link hands this server's URL and a signed token to the app. After that
 * the app talks only to /api/stones/*, on the stateless bearer-token firewall.
 */
#[IsGranted('ROLE_USER')]
final class StoneAppController extends AbstractController
{
    #[Route('/stones/pair', name: 'stone_app_pair', methods: ['GET'])]
    public function pair(Request $request, StoneAppToken $tokens): Response
    {
        /** @var User $user */
        $user = $this->getUser();
        $link = 'stonecam://pair?'.http_build_query([
            'server' => $request->getSchemeAndHttpHost(),
            'token' => $tokens->issue($user),
            'user' => $user->getUserIdentifier(),
        ]);

        return $this->render('stone/pair.html.twig', ['link' => $link, 'server' => $request->getSchemeAndHttpHost()]);
    }

    /** The app calls this right after pairing to show who it is signed in as. */
    #[Route('/api/stones/me', name: 'stone_app_me', methods: ['GET'])]
    public function me(): JsonResponse
    {
        return $this->json(['user' => $this->getUser()?->getUserIdentifier()]);
    }

    #[Route('/api/stones/upload', name: 'stone_app_upload', methods: ['POST'])]
    public function upload(Request $request, StoneCaptureUpload $uploader): JsonResponse
    {
        $file = $request->files->get('file');
        if (!$file instanceof UploadedFile) {
            return $this->json(['error' => 'Photo is required.'], 422);
        }
        try {
            return $this->json($uploader->upload($file, $request->request->getString('metadata'), (string) $this->getUser()->getId()));
        } catch (\InvalidArgumentException $e) {
            return $this->json(['error' => $e->getMessage()], 422);
        } catch (\DomainException $e) {
            return $this->json(['error' => $e->getMessage()], 409);
        } catch (\RuntimeException|\Symfony\Contracts\HttpClient\Exception\ExceptionInterface $e) {
            return $this->json(['error' => 'Storage unavailable or unconfirmed: '.$e->getMessage()], 503);
        }
    }
}
